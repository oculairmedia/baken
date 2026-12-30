package ca.oculair.baken.ui.canvas

import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.CancellationException
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import kotlin.math.roundToInt

// Use the renderer's codecs: native ImageIO can read a PNG yet fail to encode opaque pixels as JPEG.
internal actual fun prepareCanvasImage(bytes: ByteArray, maxEdge: Int): CanvasImage? = runCatching {
    Image.makeFromEncoded(bytes).use { source -> source.scaledImage(maxEdge) }
}.getOrElse { failure ->
    if (failure !is Exception || failure is CancellationException) throw failure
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

/** Exercise the production attachment path in packaged builds, including opaque PNG to JPEG conversion. */
fun probeOpaqueAttachment(png: ByteArray): String {
    val photo = checkNotNull(prepareCanvasImage(png)) { "opaque PNG conversion failed" }
    check(imageFormat(photo.bytes) == "jpeg") { "expected JPEG output" }
    val decoded = checkNotNull(prepareCanvasImage(photo.bytes)) { "JPEG import failed" }
    check(decoded.width == 2 && decoded.height == 2)
    return "${photo.bytes.size} bytes ${decoded.width}x${decoded.height}"
}
