package net.nebupookins.sellyourshit

import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * An uploaded photo that is known to decode as an image, together with the resized JPEG
 * copy that is served to browsers and sent to Claude. The only way to obtain one is
 * [decode], so storing an undecodable upload (which would otherwise be saved under a
 * `.jpg` name and make every later Claude request for the item fail) is unrepresentable.
 */
class UploadedPhoto private constructor(val original: ByteArray, val resized: ByteArray) {
    companion object {
        /** Returns null if [bytes] is not an image format the JDK can decode (JPEG, PNG, ...). */
        fun decode(bytes: ByteArray): UploadedPhoto? {
            // Corrupt or crafted files can make the JDK decoders throw arbitrary runtime
            // exceptions, not just IOException; all of them mean "not a usable image".
            return try {
                ImageIO.read(bytes.inputStream())?.let { UploadedPhoto(bytes, resize(it, ExifOrientation.of(bytes))) }
            } catch (_: Exception) {
                null
            }
        }

        private fun resize(orig: BufferedImage, orientation: ExifOrientation, maxDim: Int = 1024, quality: Float = 0.85f): ByteArray {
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
}
