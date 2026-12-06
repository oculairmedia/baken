package io.ak1.drawbox.input

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reads image URIs supplied by Android's Compose clipboard and resolves them off the UI thread.
 */
@Composable
actual fun rememberClipboardImageReader(): suspend () -> ClipboardImage? {
    val clipboard = LocalClipboard.current
    val resolver = LocalContext.current.contentResolver
    return remember(clipboard, resolver) { suspend { readClipboardImage(clipboard, resolver) } }
}

private suspend fun readClipboardImage(clipboard: Clipboard, resolver: ContentResolver): ClipboardImage? {
    val clip = try {
        clipboard.getClipEntry()?.clipData
    } catch (_: SecurityException) {
        null
    } ?: return null
    return withContext(Dispatchers.IO) {
        (0 until clip.itemCount).firstNotNullOfOrNull { index ->
            clip.getItemAt(index).uri?.toImagePayload(resolver)
        }
    }
}

private fun Uri.toImagePayload(resolver: ContentResolver): ClipboardImage? {
    // A clipboard URI can point at any stream: read at most MAX_PASTE_BYTES.
    val raw = try {
        resolver.openInputStream(this)?.use { it.readAtMost(MAX_PASTE_BYTES) }
    } catch (e: Exception) {
        null
    } ?: return null

    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
    if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
    if (opts.outWidth.toLong() * opts.outHeight > MAX_PASTE_PIXELS) return null

    // The original bytes, not a PNG re-encode: re-encoding needed a full-resolution decode (an
    // out-of-memory risk on large photos) and dropped the EXIF orientation. Every format
    // BitmapFactory measured above is one the canvas can decode.
    return ClipboardImage(raw, Size(opts.outWidth.toFloat(), opts.outHeight.toFloat()))
}

/** The whole stream, or null when it is longer than [limit] bytes. */
private fun InputStream.readAtMost(limit: Int): ByteArray? {
    val out = ByteArrayOutputStream(64 * 1024)
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = read(buffer)
        if (read < 0) return out.toByteArray()
        if (out.size() + read > limit) return null
        out.write(buffer, 0, read)
    }
}

private const val MAX_PASTE_BYTES = 50 * 1024 * 1024
private const val MAX_PASTE_PIXELS = 100_000_000L
