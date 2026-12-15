package net.nebupookins.sellyourshit

import com.charleskorn.kaml.Yaml
import org.slf4j.LoggerFactory
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

class ItemRepository(private val dataDir: File) {
    private val logger = LoggerFactory.getLogger(ItemRepository::class.java)
    private val itemsDir = File(dataDir, "items").also { it.mkdirs() }
    private val photosDir = File(dataDir, "photos")

    /** Serialises every read-modify-write of item files; see [modifyItem]. */
    private val writeLock = Any()

    fun createItem(rawDescription: String): Item {
        val now = Instant.now().toString()
        val item = Item(
            id = UUID.randomUUID().toString(),
            rawDescription = rawDescription,
            createdAt = now,
            updatedAt = now
        )
        saveItem(item)
        return item
    }

    fun listItems(): List<Item> {
        // Older versions staged writes in "<id>.tmp.yaml"; a crash could leave one behind.
        return (itemsDir.listFiles { f -> f.extension == "yaml" && !f.name.endsWith(".tmp.yaml") } ?: emptyArray())
            .mapNotNull { file ->
                try {
                    Yaml.default.decodeFromString(Item.serializer(), file.readText())
                } catch (e: Exception) {
                    logger.warn("Failed to read item file ${file.name}: ${e.message}")
                    null
                }
            }
            .sortedByDescending { it.createdAt }
    }

    fun getItem(id: String): Item? {
        // Ids arrive from URL path parameters, which Ktor percent-decodes (so "%2F"
        // becomes "/"); refuse anything that could resolve outside itemsDir.
        if (!isPlainFileName(id)) return null
        val file = File(itemsDir, "$id.yaml")
        if (!file.exists()) return null
        return try {
            Yaml.default.decodeFromString(Item.serializer(), file.readText())
        } catch (e: Exception) {
            logger.warn("Failed to read item $id: ${e.message}")
            null
        }
    }

    fun updateItem(id: String, rawDescription: String? = null): Item? =
        modifyItem(id) { item, now ->
            item.copy(rawDescription = rawDescription ?: item.rawDescription, updatedAt = now)
        }

    fun archiveItem(id: String): Item? =
        modifyItem(id) { item, now ->
            if (item.archivedAt != null) item else item.copy(archivedAt = now, updatedAt = now)
        }

    fun addPhoto(itemId: String, bytes: ByteArray): Item? {
        if (getItem(itemId) == null) return null
        val filename = "${UUID.randomUUID()}.jpg"
        File(photosDir, "$itemId/original").also { it.mkdirs() }
        File(photosDir, "$itemId/resized").also { it.mkdirs() }
        photoFile(itemId, "original", filename).writeBytes(bytes)
        photoFile(itemId, "resized", filename).writeBytes(processImage(bytes))
        return modifyItem(itemId) { item, now -> item.copy(photos = item.photos + filename, updatedAt = now) }
    }

    fun deletePhoto(itemId: String, filename: String): Item? =
        modifyItem(itemId) { item, now ->
            // Only touch files the item actually owns; `filename` is untrusted input.
            if (filename !in item.photos) {
                item
            } else {
                photoFile(itemId, "original", filename).delete()
                photoFile(itemId, "resized", filename).delete()
                item.copy(photos = item.photos - filename, updatedAt = now)
            }
        }

    /**
     * Reorders the item's photos. [order] is treated as a ranking only: unknown and
     * duplicate names are ignored, and photos it omits (e.g. ones uploaded after the
     * client last fetched the item) keep their relative order at the end. Reordering
     * can therefore never add, drop or duplicate a photo.
     */
    fun reorderPhotos(itemId: String, order: List<String>): Item? =
        modifyItem(itemId) { item, now ->
            val ranked = order.filter { it in item.photos }.distinct()
            item.copy(photos = ranked + (item.photos - ranked.toSet()), updatedAt = now)
        }

    fun addGeneratedListing(
        itemId: String,
        platformId: String,
        fields: Map<String, String>,
        askingPrice: Double?
    ): Item? =
        modifyItem(itemId) { item, now ->
            val listing = Listing(
                id = UUID.randomUUID().toString(),
                platformId = platformId,
                status = ListingStatus.DRAFT,
                generatedFields = fields,
                askingPrice = askingPrice,
                createdAt = now,
                updatedAt = now
            )
            val listings = if (item.listings.any { it.platformId == platformId }) {
                item.listings.map { if (it.platformId == platformId) listing else it }
            } else {
                item.listings + listing
            }
            item.copy(listings = listings, updatedAt = now)
        }

    fun updateListing(
        listingId: String,
        fields: Map<String, String>,
        askingPrice: Double?,
        notes: String,
        postedAt: String? = null,
        expiresAt: String? = null,
        externalId: String? = null
    ): Listing? =
        modifyListing(listingId) { existing, now ->
            existing.copy(
                generatedFields = fields,
                askingPrice = askingPrice,
                notes = notes,
                postedAt = postedAt ?: existing.postedAt,
                expiresAt = expiresAt ?: existing.expiresAt,
                externalId = externalId ?: existing.externalId,
                updatedAt = now
            )
        }

    fun applyPriceDrop(listingId: String, newPrice: Double): Listing? =
        modifyListing(listingId) { existing, now ->
            existing.copy(
                askingPrice = newPrice,
                priceHistory = existing.priceHistory + PriceHistoryEntry(
                    price = existing.askingPrice ?: newPrice,
                    reason = "decay",
                    date = now
                ),
                updatedAt = now
            )
        }

    fun markItemAsSold(itemId: String): Item? =
        modifyItem(itemId) { item, now ->
            val listings = item.listings.map { listing ->
                if (listing.status.isClosed) listing else listing.copy(status = ListingStatus.SOLD, updatedAt = now)
            }
            item.copy(listings = listings, archivedAt = now, updatedAt = now)
        }

    fun markListingStatus(listingId: String, status: ListingStatus): Listing? =
        modifyListing(
            listingId,
            // Auto-archive once closing this listing closes the whole item
            finishItem = { item, now -> if (status.isClosed && item.isClosed) item.copy(archivedAt = now) else item }
        ) { existing, now -> existing.copy(status = status, updatedAt = now) }

    fun listArchivedItems(): List<Item> {
        return listItems().filter { it.archivedAt != null }
    }

    fun renewListing(listingId: String, newPrice: Double?, dropPercent: Double, newExpiresAt: String? = null): Listing? =
        modifyListing(listingId) { existing, now ->
            val oldPrice = existing.askingPrice
            val effectiveNewPrice = newPrice ?: oldPrice?.let {
                Math.round(it * (1.0 - dropPercent) * 100.0) / 100.0
            } ?: return@modifyListing null
            existing.copy(
                askingPrice = effectiveNewPrice,
                expiresAt = newExpiresAt ?: existing.expiresAt,
                priceHistory = existing.priceHistory + PriceHistoryEntry(
                    price = oldPrice ?: effectiveNewPrice,
                    reason = "decay",
                    date = now
                ),
                updatedAt = now
            )
        }

    fun markListingPosted(listingId: String, postedAt: String, expiresAt: String, externalId: String?): Listing? =
        modifyListing(listingId) { existing, now ->
            val priceEntry = existing.askingPrice?.let {
                PriceHistoryEntry(price = it, reason = "initial", date = postedAt)
            }
            existing.copy(
                status = ListingStatus.ACTIVE,
                postedAt = postedAt,
                expiresAt = expiresAt,
                externalId = externalId,
                priceHistory = existing.priceHistory + listOfNotNull(priceEntry),
                updatedAt = now
            )
        }

    /**
     * Applies [transform] to item [id] and persists the result, as one atomic step with
     * respect to every other mutation. Concurrent requests (e.g. an auto-save racing a
     * status change) would otherwise each read the same snapshot and the later save would
     * silently discard the earlier one's changes. Returns null if the item does not exist.
     */
    private fun modifyItem(id: String, transform: (item: Item, now: String) -> Item): Item? =
        synchronized(writeLock) {
            val item = getItem(id) ?: return null
            transform(item, Instant.now().toString()).also { if (it != item) saveItem(it) }
        }

    /**
     * Like [modifyItem], but locates the item owning [listingId] and replaces that listing
     * with [transform]'s result (a null result aborts without saving). [finishItem] may
     * further adjust the item after the listing has been replaced.
     */
    private fun modifyListing(
        listingId: String,
        finishItem: (item: Item, now: String) -> Item = { item, _ -> item },
        transform: (listing: Listing, now: String) -> Listing?
    ): Listing? =
        synchronized(writeLock) {
            val item = listItems().firstOrNull { item -> item.listings.any { it.id == listingId } } ?: return null
            val now = Instant.now().toString()
            val updated = transform(item.listings.first { it.id == listingId }, now) ?: return null
            val listings = item.listings.map { if (it.id == listingId) updated else it }
            saveItem(finishItem(item.copy(listings = listings, updatedAt = now), now))
            updated
        }

    private fun parseInstant(s: String): Instant? =
        runCatching { Instant.parse(s) }.getOrNull()
            ?: runCatching { LocalDate.parse(s).atStartOfDay(ZoneOffset.UTC).toInstant() }.getOrNull()

    fun getDashboard(decayConfig: DecayConfig, zoneOffset: ZoneOffset? = null): DashboardResponse {
        val now = Instant.now()

        val renewalQueue = mutableListOf<DashboardEntry>()
        val activeListings = mutableListOf<DashboardEntry>()
        val closedItems = mutableListOf<Item>()
        val needsAction = mutableListOf<DashboardEntry>()

        for (item in listItems()) {
            val nonDraftListings = item.listings.filter { it.status != ListingStatus.DRAFT }
            if (item.isClosed) {
                closedItems.add(item)
                continue
            }

            if (item.archivedAt != null) continue

            val hasAnySold = nonDraftListings.any { it.status == ListingStatus.SOLD }

            for (listing in item.listings) {
                if (listing.status != ListingStatus.ACTIVE) {
                    if (hasAnySold && !listing.status.isClosed) {
                        val postedAtInstant = listing.postedAt?.let { parseInstant(it) }
                        val daysActive = postedAtInstant?.let { ChronoUnit.DAYS.between(it, now).toInt() }
                        needsAction.add(
                            DashboardEntry(
                                itemId = item.id,
                                itemDescription = item.rawDescription,
                                itemThumbnail = item.photos.firstOrNull(),
                                listingId = listing.id,
                                platformId = listing.platformId,
                                title = listing.generatedFields["title"] ?: item.rawDescription.take(60),
                                askingPrice = listing.askingPrice,
                                postedAt = listing.postedAt,
                                expiresAt = listing.expiresAt,
                                daysActive = daysActive,
                                externalId = listing.externalId
                            )
                        )
                    }
                    continue
                }

                // If any listing on this item is already sold, don't show renewal/decay
                // prompts — the user just needs to close out the remaining listings.
                if (hasAnySold) {
                    val postedAtInstant = listing.postedAt?.let { parseInstant(it) }
                    val daysActive = postedAtInstant?.let { ChronoUnit.DAYS.between(it, now).toInt() }
                    val entry = DashboardEntry(
                        itemId = item.id,
                        itemDescription = item.rawDescription,
                        itemThumbnail = item.photos.firstOrNull(),
                        listingId = listing.id,
                        platformId = listing.platformId,
                        title = listing.generatedFields["title"] ?: item.rawDescription.take(60),
                        askingPrice = listing.askingPrice,
                        postedAt = listing.postedAt,
                        expiresAt = listing.expiresAt,
                        daysActive = daysActive,
                        externalId = listing.externalId
                    )
                    activeListings.add(entry)
                    needsAction.add(entry)
                    continue
                }

                val postedAtInstant = listing.postedAt?.let { parseInstant(it) }
                val expiresAtInstant = listing.expiresAt?.let { parseInstant(it) }
                val daysActive = postedAtInstant?.let { ChronoUnit.DAYS.between(it, now).toInt() }

                val isExpired = if (zoneOffset != null && listing.expiresAt != null) {
                    val expiresLocalDate = runCatching { LocalDate.parse(listing.expiresAt) }.getOrNull()
                    if (expiresLocalDate != null) {
                        val todayInOffset = now.atOffset(zoneOffset).toLocalDate()
                        expiresLocalDate.isBefore(todayInOffset)
                    } else {
                        expiresAtInstant != null && expiresAtInstant.isBefore(now)
                    }
                } else {
                    expiresAtInstant != null && expiresAtInstant.isBefore(now)
                }
                val lastDecayDate = listing.priceHistory
                    .lastOrNull { it.reason == "decay" }?.date
                    ?.let { parseInstant(it) }
                val decayReference = lastDecayDate ?: postedAtInstant
                val isDecayDue = decayReference != null && ChronoUnit.DAYS.between(decayReference, now) >= decayConfig.checkIntervalDays

                val reasons = buildList {
                    if (isExpired) add("expired")
                    if (isDecayDue) add("decay-due")
                }

                val suggestedDropPrice = if (isDecayDue && listing.askingPrice != null) {
                    (listing.askingPrice * (1.0 - decayConfig.dropPercent)).let { Math.round(it * 100.0) / 100.0 }
                } else null

                val entry = DashboardEntry(
                    itemId = item.id,
                    itemDescription = item.rawDescription,
                    itemThumbnail = item.photos.firstOrNull(),
                    listingId = listing.id,
                    platformId = listing.platformId,
                    title = listing.generatedFields["title"] ?: item.rawDescription.take(60),
                    askingPrice = listing.askingPrice,
                    postedAt = listing.postedAt,
                    expiresAt = listing.expiresAt,
                    daysActive = daysActive,
                    renewalReasons = reasons,
                    externalId = listing.externalId,
                    suggestedDropPrice = suggestedDropPrice,
                    dropPercent = if (isDecayDue) decayConfig.dropPercent else null
                )

                activeListings.add(entry)
                if (reasons.isNotEmpty()) renewalQueue.add(entry)
            }
        }

        return DashboardResponse(
            renewalQueue = renewalQueue,
            activeListings = activeListings.sortedWith(compareBy(nullsLast()) { it.expiresAt }),
            closedItems = closedItems,
            needsAction = needsAction
        )
    }

    /** Returns the resized copy of [filename] only if it is one of the item's own photos. */
    fun getResizedPhotoFile(itemId: String, filename: String): File? =
        getItem(itemId)
            ?.takeIf { filename in it.photos }
            ?.let { photoFile(itemId, "resized", filename) }

    private fun photoFile(itemId: String, variant: String, filename: String): File =
        File(photosDir, "$itemId/$variant/$filename")

    private fun isPlainFileName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == '\u0000' }

    /**
     * Writes [item] atomically: the YAML goes to a uniquely named temp file (whose `.tmp`
     * extension keeps [listItems] from ever reading it) which then replaces the real file
     * in one rename, so readers never observe a partially written item.
     */
    fun saveItem(item: Item) {
        val yaml = Yaml.default.encodeToString(Item.serializer(), item)
        val tmp = File(itemsDir, "${item.id}.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(yaml)
            Files.move(tmp.toPath(), File(itemsDir, "${item.id}.yaml").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun processImage(bytes: ByteArray, maxDim: Int = 1024, quality: Float = 0.85f): ByteArray {
        val orig = ImageIO.read(bytes.inputStream()) ?: return bytes
        val orientation = ExifOrientation.of(bytes)
        val (w, h) = if (orientation.swapsDimensions) orig.height to orig.width else orig.width to orig.height
        val (newW, newH) = if (w <= maxDim && h <= maxDim) {
            w to h
        } else {
            val ratio = minOf(maxDim.toDouble() / w, maxDim.toDouble() / h)
            (w * ratio).toInt() to (h * ratio).toInt()
        }
        val output = BufferedImage(newW, newH, BufferedImage.TYPE_INT_RGB)
        val g = output.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        // Scale the upright image to fit, after first rotating/flipping it upright.
        val toOutput = AffineTransform.getScaleInstance(newW.toDouble() / w, newH.toDouble() / h)
            .apply { concatenate(orientation.transform(orig.width, orig.height)) }
        g.drawImage(orig, toOutput, null)
        g.dispose()
        val bos = ByteArrayOutputStream()
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val ios = ImageIO.createImageOutputStream(bos)
        writer.output = ios
        val param = writer.defaultWriteParam
        param.compressionMode = ImageWriteParam.MODE_EXPLICIT
        param.compressionQuality = quality
        writer.write(null, IIOImage(output, null, null), param)
        writer.dispose()
        ios.close()
        return bos.toByteArray()
    }
}
