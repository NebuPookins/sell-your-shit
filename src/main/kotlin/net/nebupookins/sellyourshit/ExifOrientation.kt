package net.nebupookins.sellyourshit

import java.awt.geom.AffineTransform
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.plugins.tiff.BaselineTIFFTagSet
import javax.imageio.plugins.tiff.TIFFTag

/**
 * The eight EXIF orientations (TIFF tag 0x0112). Cameras, phones especially, often store
 * pixels in sensor order and rely on this tag to say how to display them. `javax.imageio`
 * ignores it, and our resized JPEGs carry no EXIF, so we must bake the rotation in.
 */
enum class ExifOrientation(val tagValue: Int, val swapsDimensions: Boolean) {
    NORMAL(1, false),
    MIRROR_HORIZONTAL(2, false),
    ROTATE_180(3, false),
    MIRROR_VERTICAL(4, false),
    TRANSPOSE(5, true),
    ROTATE_90_CW(6, true),
    TRANSVERSE(7, true),
    ROTATE_270_CW(8, true);

    /**
     * Maps a source image of [width] x [height] pixels onto an upright canvas
     * (whose dimensions are swapped when [swapsDimensions]).
     */
    fun transform(width: Int, height: Int): AffineTransform {
        val w = width.toDouble()
        val h = height.toDouble()
        // AffineTransform(m00, m10, m01, m11, m02, m12): x' = m00*x + m01*y + m02, y' = m10*x + m11*y + m12
        return when (this) {
            NORMAL -> AffineTransform()
            MIRROR_HORIZONTAL -> AffineTransform(-1.0, 0.0, 0.0, 1.0, w, 0.0)
            ROTATE_180 -> AffineTransform(-1.0, 0.0, 0.0, -1.0, w, h)
            MIRROR_VERTICAL -> AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, h)
            TRANSPOSE -> AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
            ROTATE_90_CW -> AffineTransform(0.0, 1.0, -1.0, 0.0, h, 0.0)
            TRANSVERSE -> AffineTransform(0.0, -1.0, -1.0, 0.0, h, w)
            ROTATE_270_CW -> AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w)
        }
    }

    companion object {
        /** Reads the orientation from JPEG [bytes]; anything unreadable or absent is [NORMAL]. */
        fun of(bytes: ByteArray): ExifOrientation =
            runCatching { exifTiff(bytes)?.let(::orientationTag) }.getOrNull()
                ?.let { value -> entries.firstOrNull { it.tagValue == value } }
                ?: NORMAL

        private fun ByteBuffer.u8(): Int = get().toInt() and 0xFF
        private fun ByteBuffer.u16(): Int = getShort().toInt() and 0xFFFF
        private fun ByteBuffer.u16(index: Int): Int = getShort(index).toInt() and 0xFFFF

        /** Returns the TIFF payload of the JPEG's APP1 "Exif" segment, if any. */
        private fun exifTiff(bytes: ByteArray): ByteBuffer? {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            if (buf.remaining() < 2 || buf.u16() != 0xFFD8) return null
            while (buf.remaining() >= 4) {
                if (buf.u8() != 0xFF) return null
                val marker = buf.u8()
                if (marker == 0xFF) { buf.position(buf.position() - 1); continue } // fill byte
                if (marker == 0xDA || marker == 0xD9) return null // start of scan / end of image
                val length = buf.u16()
                if (length < 2 || length - 2 > buf.remaining()) return null
                val segment = buf.slice(buf.position(), length - 2)
                buf.position(buf.position() + length - 2)
                // "Exif\0\0" header
                if (marker == 0xE1 && segment.remaining() >= 6 &&
                    segment.getInt(0) == 0x45786966 && segment.getShort(4).toInt() == 0
                ) return segment.slice(6, segment.remaining() - 6)
            }
            return null
        }

        private fun orientationTag(tiff: ByteBuffer): Int? {
            tiff.order(
                when (tiff.u16(0)) {
                    0x4949 -> ByteOrder.LITTLE_ENDIAN // "II"
                    0x4D4D -> ByteOrder.BIG_ENDIAN    // "MM"
                    else -> return null
                }
            )
            val ifd0 = tiff.getInt(4)
            return (0 until tiff.u16(ifd0))
                .firstNotNullOfOrNull { i ->
                    val entry = ifd0 + 2 + i * 12
                    entry.takeIf { tiff.u16(it) == BaselineTIFFTagSet.TAG_ORIENTATION }
                }
                ?.takeIf { tiff.u16(it + 2) == TIFFTag.TIFF_SHORT }
                ?.let { tiff.u16(it + 8) }
        }
    }
}
