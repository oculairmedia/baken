package ca.oculair.baken.data.controller.node.iroh.preview

import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.roundToInt

/** Read only frame zero, including for animated GIF. Inspect dimensions before allocating pixels. */
internal actual fun renderPreview(bytes: ByteArray, edge: Int): Preview? = runCatching {
    MemoryCacheImageInputStream(bytes.inputStream()).use { input ->
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
        try {
            reader.input = input
            val w = reader.getWidth(0)
            val h = reader.getHeight(0)
            require(w.toLong() * h in 1L..40_000_000L)
            val step = maxOf(1, maxOf(w, h) / edge)
            val spec = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
            val image = reader.read(0, spec)
            Preview(w, h, jpeg(image.scaled(edge)))
        } finally {
            reader.dispose()
        }
    }
}.getOrNull()

private fun BufferedImage.scaled(edge: Int): BufferedImage {
    val ratio = minOf(1.0, edge.toDouble() / maxOf(width, height))
    val w = (width * ratio).roundToInt().coerceAtLeast(1)
    val h = (height * ratio).roundToInt().coerceAtLeast(1)
    val target = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val graphics = target.createGraphics()
    try {
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        graphics.drawImage(this, 0, 0, w, h, Color.WHITE, null)
    } finally {
        graphics.dispose()
    }
    return target
}

private fun jpeg(image: BufferedImage): ByteArray {
    val bytes = ByteArrayOutputStream()
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    try {
        MemoryCacheImageOutputStream(bytes).use { output ->
            writer.output = output
            val spec = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = 0.8f
            }
            writer.write(null, IIOImage(image, null, null), spec)
        }
    } finally {
        writer.dispose()
    }
    return bytes.toByteArray()
}
