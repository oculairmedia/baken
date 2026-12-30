package ca.oculair.baken.ui.canvas

import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import kotlin.math.roundToInt

// Use the renderer's codecs: native ImageIO can read a PNG yet fail to encode opaque pixels as JPEG.
internal actual fun prepareCanvasImage(bytes: ByteArray, maxEdge: Int): CanvasImage? = try {
    Image.makeFromEncoded(bytes).use { source -> source.scaledImage(maxEdge) }
} catch (failure: Exception) {
    Telemetry.event(
        "CanvasImage", "codec.failed", "class" attr failure.javaClass.simpleName,
        "bytes" attr bytes.size, "format" attr imageFormat(bytes),
    )
    null
}

private fun imageFormat(bytes: ByteArray): String = when (bytes.firstOrNull()) {
    0x89.toByte() -> "png"
    0xff.toByte() -> "jpeg"
    else -> "other"
}

private fun Image.scaledImage(maxEdge: Int): CanvasImage {
    val scale = minOf(1f, maxEdge.toFloat() / maxOf(width, height))
    val w = (width * scale).roundToInt().coerceAtLeast(1)
    val h = (height * scale).roundToInt().coerceAtLeast(1)
    val format = if (imageInfo.colorAlphaType == ColorAlphaType.OPAQUE) EncodedImageFormat.JPEG else EncodedImageFormat.PNG
    return Surface.makeRasterN32Premul(w, h).use { surface ->
        surface.canvas.drawImageRect(this, Rect.makeWH(width.toFloat(), height.toFloat()), Rect.makeWH(w.toFloat(), h.toFloat()))
        surface.makeImageSnapshot().use { scaled ->
            checkNotNull(scaled.encodeToData(format, JPEG_QUALITY)).use { CanvasImage(it.bytes, w, h) }
        }
    }
}

private const val JPEG_QUALITY = 85
