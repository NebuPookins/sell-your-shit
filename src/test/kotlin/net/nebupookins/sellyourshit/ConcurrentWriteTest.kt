package net.nebupookins.sellyourshit

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class ConcurrentWriteTest {

    private fun newDataDir(): File = Files.createTempDirectory("sell-your-shit-concurrent").toFile()

    /** Runs [tasks] on separate threads, released at the same moment, and waits for all of them. */
    private fun runConcurrently(tasks: List<() -> Any?>) {
        val pool = Executors.newFixedThreadPool(tasks.size)
        val start = CountDownLatch(1)
        val futures = tasks.map { task -> pool.submit { start.await(); task() } }
        start.countDown()
        futures.forEach { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
    }

    @Test
    fun `concurrent writes to one item never lose an update`() {
        val repo = ItemRepository(newDataDir())
        val item = repo.createItem("desk")
        val platforms = (1..16).map { "platform-$it" }

        runConcurrently(platforms.map { p -> { repo.addGeneratedListing(item.id, p, mapOf("title" to p), 10.0) } })

        assertEquals(platforms.toSet(), repo.getItem(item.id)!!.listings.map { it.platformId }.toSet())
    }

    @Test
    fun `concurrent listing edits and status changes are both persisted`() {
        val repo = ItemRepository(newDataDir())
        val item = repo.createItem("chair")
        val listingIds = (1..8).map { p ->
            repo.addGeneratedListing(item.id, "platform-$p", emptyMap(), 10.0)!!.listings.last().id
        }

        runConcurrently(listingIds.flatMap { id ->
            listOf(
                { repo.updateListing(id, mapOf("title" to "edited-$id"), 20.0, "note") },
                { repo.markListingStatus(id, ListingStatus.CANCELLED) },
            )
        })

        val listings = repo.getItem(item.id)!!.listings
        assertEquals(listingIds.size, listings.size)
        listings.forEach {
            assertEquals(ListingStatus.CANCELLED, it.status)
            assertEquals("edited-${it.id}", it.generatedFields["title"])
        }
    }

    @Test
    fun `no temporary files are left behind or listed as items`() {
        val dir = newDataDir()
        val repo = ItemRepository(dir)
        val item = repo.createItem("lamp")
        runConcurrently((1..8).map { n -> { repo.updateItem(item.id, "lamp $n") } })

        assertEquals(listOf("${item.id}.yaml"), File(dir, "items").list()!!.toList())
        assertEquals(1, repo.listItems().size)
    }

    @Test
    fun `temp files left by a crashed save are not listed as items`() {
        val dir = newDataDir()
        val repo = ItemRepository(dir)
        val item = repo.createItem("rug")
        File(dir, "items/${item.id}.yaml").copyTo(File(dir, "items/${item.id}.tmp.yaml"))

        assertEquals(listOf(item.id), repo.listItems().map { it.id })
    }
}
