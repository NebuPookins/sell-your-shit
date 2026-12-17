package net.nebupookins.sellyourshit

import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Uploads that are not decodable images must be rejected up front. Otherwise they are
 * stored under a `.jpg` name, served as broken images, and sent to Claude as JPEG data,
 * making every later listing generation for the item fail.
 */
class PhotoUploadValidationTest {

    private val settings = AppSettings(
        config = AppConfig(DecayConfig(checkIntervalDays = 14, dropPercent = 0.1)),
        platforms = emptyList()
    )
    private val json = Json { ignoreUnknownKeys = true }

    private fun png(): ByteArray =
        ByteArrayOutputStream().also { ImageIO.write(BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", it) }
            .toByteArray()

    private fun photoForm(vararg files: ByteArray, description: String? = null) = formData {
        description?.let { append("rawDescription", it) }
        files.forEachIndexed { i, bytes ->
            append("photos", bytes, Headers.build {
                append(HttpHeaders.ContentDisposition, "filename=\"photo$i\"")
                append(HttpHeaders.ContentType, "application/octet-stream")
            })
        }
    }

    private fun tempDataDir(): File = Files.createTempDirectory("sell-your-shit-upload").toFile()

    @Test
    fun `creating an item with a non-image upload is rejected and creates nothing`() {
        val dataDir = tempDataDir()
        testApplication {
            application { module(settings, "test-key", dataDir) }
            val response = client.submitFormWithBinaryData(
                "/api/v1/items", photoForm(png(), "not an image".toByteArray(), description = "Lamp")
            )
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(emptyList(), ItemRepository(dataDir).listItems())
        }
    }

    @Test
    fun `adding a non-image photo is rejected and leaves the item unchanged`() {
        val dataDir = tempDataDir()
        val item = ItemRepository(dataDir).createItem("Lamp")
        testApplication {
            application { module(settings, "test-key", dataDir) }
            val response = client.submitFormWithBinaryData(
                "/api/v1/items/${item.id}/photos", photoForm(png(), "GIF89a-but-not-really".toByteArray())
            )
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(item, ItemRepository(dataDir).getItem(item.id))
            assertTrue(File(dataDir, "photos/${item.id}").listFiles().isNullOrEmpty())
        }
    }

    @Test
    fun `valid image uploads are stored and served`() {
        val dataDir = tempDataDir()
        testApplication {
            application { module(settings, "test-key", dataDir) }
            val response = client.submitFormWithBinaryData("/api/v1/items", photoForm(png(), description = "Lamp"))
            assertEquals(HttpStatusCode.Created, response.status)
            val item = json.decodeFromString(Item.serializer(), response.bodyAsText())
            val served = client.get("/photos/${item.id}/${item.photos.single()}")
            assertEquals(HttpStatusCode.OK, served.status)
            assertTrue(ImageIO.read(served.readRawBytes().inputStream()) != null)
        }
    }
}
