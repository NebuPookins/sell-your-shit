package net.nebupookins.sellyourshit

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phone cameras store pixels in sensor order plus an EXIF Orientation tag. The resized
 * copy we serve (and send to Claude) has no EXIF, so it must come out already upright.
 */
class PhotoOrientationTest {

    /** A 40x20 landscape JPEG whose left half is red and right half is blue. */
    private fun landscapeJpeg(): ByteArray {
        val img = BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB)
        img.createGraphics().apply {
            color = Color.RED; fillRect(0, 0, 20, 20)
            color = Color.BLUE; fillRect(20, 0, 20, 20)
            dispose()
        }
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpeg", it) }.toByteArray()
    }

    /** Inserts an APP1 Exif segment carrying [orientation] right after the JPEG's SOI marker. */
    private fun withOrientation(jpeg: ByteArray, orientation: Int, order: ByteOrder): ByteArray {
        val tiff = ByteBuffer.allocate(26).order(order).apply {
            put(if (order == ByteOrder.LITTLE_ENDIAN) "II".toByteArray() else "MM".toByteArray())
            putShort(42); putInt(8)                       // TIFF header, IFD0 at offset 8
            putShort(1)                                   // one entry
            putShort(0x0112); putShort(3); putInt(1)      // Orientation, SHORT, count 1
            putShort(orientation.toShort()); putShort(0)  // value (padded to 4 bytes)
            putInt(0)                                     // no next IFD
        }.array()
        val payload = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + tiff
        val segment = ByteBuffer.allocate(4 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putShort(0xFFE1.toShort()).putShort((payload.size + 2).toShort()).put(payload).array()
        return jpeg.copyOfRange(0, 2) + segment + jpeg.copyOfRange(2, jpeg.size)
    }

    private fun resize(bytes: ByteArray): BufferedImage {
        val repo = ItemRepository(Files.createTempDirectory("sell-your-shit-orient").toFile())
        val item = repo.createItem("x")
        val filename = repo.addPhotos(item.id, listOf(UploadedPhoto.decode(bytes)!!))!!.photos.single()
        val file: File = repo.getResizedPhotoFile(item.id, filename)!!
        return ImageIO.read(file)
    }

    private fun BufferedImage.colorAt(x: Int, y: Int) = Color(getRGB(x, y))
    private fun Color.isMostlyRed() = red > 200 && blue < 60
    private fun Color.isMostlyBlue() = blue > 200 && red < 60

    @Test
    fun `photo without EXIF keeps its layout`() {
        val out = resize(landscapeJpeg())
        assertEquals(40 to 20, out.width to out.height)
        assertTrue(out.colorAt(5, 10).isMostlyRed())
        assertTrue(out.colorAt(35, 10).isMostlyBlue())
    }

    @Test
    fun `orientation 6 (big-endian EXIF) is rotated 90 degrees clockwise`() {
        val out = resize(withOrientation(landscapeJpeg(), 6, ByteOrder.BIG_ENDIAN))
        assertEquals(20 to 40, out.width to out.height)
        assertTrue(out.colorAt(10, 5).isMostlyRed(), "original left edge should now be at the top")
        assertTrue(out.colorAt(10, 35).isMostlyBlue())
    }

    @Test
    fun `orientation 8 (little-endian EXIF) is rotated 90 degrees counter-clockwise`() {
        val out = resize(withOrientation(landscapeJpeg(), 8, ByteOrder.LITTLE_ENDIAN))
        assertEquals(20 to 40, out.width to out.height)
        assertTrue(out.colorAt(10, 5).isMostlyBlue(), "original right edge should now be at the top")
        assertTrue(out.colorAt(10, 35).isMostlyRed())
    }

    @Test
    fun `orientation 3 is rotated 180 degrees`() {
        val out = resize(withOrientation(landscapeJpeg(), 3, ByteOrder.BIG_ENDIAN))
        assertEquals(40 to 20, out.width to out.height)
        assertTrue(out.colorAt(5, 10).isMostlyBlue())
        assertTrue(out.colorAt(35, 10).isMostlyRed())
    }

    @Test
    fun `malformed EXIF falls back to the stored layout`() {
        val corrupt = withOrientation(landscapeJpeg(), 6, ByteOrder.BIG_ENDIAN)
            .also { it[2 + 4 + 6 + 4] = 0x7F } // corrupt the IFD0 offset to point out of bounds
        val out = resize(corrupt)
        assertEquals(40 to 20, out.width to out.height)
    }
}
