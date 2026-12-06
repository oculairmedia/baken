package io.ak1.drawbox.input

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Size
import kotlin.coroutines.resume
import kotlin.js.ExperimentalWasmJsInterop
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.skia.Image
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get

@Composable
actual fun rememberClipboardImageReader(): suspend () -> ClipboardImage? =
    remember { suspend { readClipboardImage() } }

private suspend fun readClipboardImage(): ClipboardImage? {
    // The browser's async clipboard provides image blobs through its Promise-based API.
    val buffer = suspendCancellableCoroutine<ArrayBuffer?> { continuation ->
        readClipboardImageAsArrayBuffer { continuation.resume(it) }
    } ?: return null
    val bytes = arrayBufferToBytes(buffer)
    val size = runCatching {
        val image = Image.makeFromEncoded(bytes)
        try {
            Size(image.width.toFloat(), image.height.toFloat())
        } finally {
            image.close()
        }
    }.getOrElse { Size.Zero }
    return ClipboardImage(bytes, size)
}

@OptIn(ExperimentalWasmJsInterop::class)
@JsFun(
    """(callback) => {
        if (typeof navigator === 'undefined' || !navigator.clipboard || !navigator.clipboard.read) {
            callback(null);
            return;
        }
        navigator.clipboard.read().then(function(items) {
            for (var i = 0; i < items.length; i++) {
                var t = items[i].types;
                for (var j = 0; j < t.length; j++) {
                    if (t[j].indexOf('image/') === 0) {
                        return items[i].getType(t[j]).then(function(blob) {
                            return blob.arrayBuffer();
                        });
                    }
                }
            }
            return null;
        }).then(callback, function() { callback(null); });
    }""",
)
private external fun readClipboardImageAsArrayBuffer(callback: (ArrayBuffer?) -> Unit)

private fun arrayBufferToBytes(buffer: ArrayBuffer): ByteArray {
    val arr = Uint8Array(buffer)
    return ByteArray(arr.length) { i -> arr[i] }
}
