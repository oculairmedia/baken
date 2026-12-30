package ca.oculair.baken.ui.canvas

import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.CancellationException
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Codec
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.EncodedOrigin
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import kotlin.math.roundToInt

// Use the renderer's codecs: native ImageIO can read a PNG yet fail to encode opaque pixels as JPEG.
internal actual fun prepareCanvasImage(bytes: ByteArray, maxEdge: Int): CanvasImage? = runCatching {
    Data.makeFromBytes(bytes).use { data ->
        Codec.makeFromData(data).use { codec -> codec.decodeAttachment(maxEdge) }
    }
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

// Codec reports incomplete input; lazy Image drawing silently fills missing pixels instead.
private fun Codec.decodeAttachment(maxEdge: Int): CanvasImage = Bitmap().use { pixels ->
    check(pixels.allocPixels(imageInfo))
    readPixels(pixels)
    Image.makeFromBitmap(pixels.setImmutable()).use { it.scaledImage(maxEdge, encodedOrigin) }
}

private fun Image.scaledImage(maxEdge: Int, origin: EncodedOrigin): CanvasImage {
    val scale = minOf(1f, maxEdge.toFloat() / maxOf(width, height))
    val w = (width * scale).roundToInt().coerceAtLeast(1)
    val h = (height * scale).roundToInt().coerceAtLeast(1)
    val format = if (imageInfo.colorAlphaType == ColorAlphaType.OPAQUE) EncodedImageFormat.JPEG else EncodedImageFormat.PNG
    val swapped = origin.ordinal >= EncodedOrigin.LEFT_TOP.ordinal
    return Surface.makeRasterN32Premul(if (swapped) h else w, if (swapped) w else h).use { surface ->
        val canvas = surface.canvas
        canvas.orient(origin, w.toFloat(), h.toFloat())
        val src = Rect.makeWH(width.toFloat(), height.toFloat())
        val dst = Rect.makeWH(w.toFloat(), h.toFloat())
        // The full image is sampled: strict source clipping disables mipmaps.
        canvas.drawImageRect(this, src, dst, FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR), null, false)
        surface.makeImageSnapshot().use { scaled ->
            checkNotNull(scaled.encodeToData(format, JPEG_QUALITY)).use { CanvasImage(it.bytes, scaled.width, scaled.height) }
        }
    }
}

// Codec returns unrotated pixels, unlike Image.makeFromEncoded.
private fun Canvas.orient(origin: EncodedOrigin, w: Float, h: Float) {
    when (origin) {
        EncodedOrigin.TOP_RIGHT -> translate(w, 0f).scale(-1f, 1f)
        EncodedOrigin.BOTTOM_RIGHT -> translate(w, h).rotate(180f)
        EncodedOrigin.BOTTOM_LEFT -> translate(0f, h).scale(1f, -1f)
        EncodedOrigin.LEFT_TOP -> rotate(90f).scale(1f, -1f)
        EncodedOrigin.RIGHT_TOP -> translate(h, 0f).rotate(90f)
        EncodedOrigin.RIGHT_BOTTOM -> translate(h, w).rotate(90f).scale(-1f, 1f)
        EncodedOrigin.LEFT_BOTTOM -> translate(0f, w).rotate(-90f)
        else -> Unit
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
