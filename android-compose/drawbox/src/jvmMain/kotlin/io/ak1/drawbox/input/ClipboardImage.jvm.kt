package io.ak1.drawbox.input

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import javax.imageio.ImageIO
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
actual fun rememberClipboardImageReader(): suspend () -> ClipboardImage? {
    val clipboard = LocalClipboard.current
    return remember(clipboard) { suspend { readJvmClipboardImage(clipboard) } }
}

@OptIn(ExperimentalComposeUiApi::class)
internal suspend fun readJvmClipboardImage(
    clipboard: Clipboard,
    systemContents: (() -> Transferable?)? = if (GraphicsEnvironment.isHeadless()) null else ::awtClipboardContents,
): ClipboardImage? {
    // The Compose clipboard works with Tao's headless AWT configuration. Where a headful
    // window does not expose an image transfer, AWT may still expose the desktop formats.
    val entry = clipboardValue { clipboard.getClipEntry()?.nativeClipEntry as? Transferable }
    return withContext(Dispatchers.IO) {
        entry?.toClipboardImage() ?: systemContents?.let { read -> clipboardValue(read)?.toClipboardImage() }
    }
}

private fun awtClipboardContents(): Transferable? =
    Toolkit.getDefaultToolkit().systemClipboard.getContents(null)

private fun Transferable.toClipboardImage(): ClipboardImage? {
    val image = clipboardValue { readImageFlavor() }
        ?: clipboardValue { readFileListFlavor() }
        ?: clipboardValue { readPngFlavor() }
        ?: return null
    return clipboardValue { image.encodeClipboardImage() }
}

private fun Transferable.readImageFlavor(): BufferedImage? =
    if (isDataFlavorSupported(DataFlavor.imageFlavor)) getTransferData(DataFlavor.imageFlavor) as? BufferedImage else null

private fun Transferable.readFileListFlavor(): BufferedImage? {
    if (!isDataFlavorSupported(DataFlavor.javaFileListFlavor)) return null
    val files = getTransferData(DataFlavor.javaFileListFlavor) as? List<*> ?: return null
    return files.asSequence().filterIsInstance<File>().firstNotNullOfOrNull { file -> clipboardValue { ImageIO.read(file) } }
}

private fun Transferable.readPngFlavor(): BufferedImage? {
    val flavor = transferDataFlavors.firstOrNull { it.mimeType.startsWith("image/png") } ?: return null
    return when (val data = getTransferData(flavor)) {
        is BufferedImage -> data
        is InputStream -> data.use { ImageIO.read(it) }
        is ByteArray -> ByteArrayInputStream(data).use { ImageIO.read(it) }
        else -> null
    }
}

private fun BufferedImage.encodeClipboardImage(): ClipboardImage? {
    // Some screenshot tools supply a custom color model. Normalize it for the PNG writer.
    val normalized = if (type == BufferedImage.TYPE_INT_ARGB || type == BufferedImage.TYPE_INT_RGB) {
        this
    } else {
        BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).apply {
            val graphics = createGraphics()
            try {
                graphics.drawImage(this@encodeClipboardImage, 0, 0, null)
            } finally {
                graphics.dispose()
            }
        }
    }
    return ByteArrayOutputStream(64 * 1024).use { output ->
        if (!ImageIO.write(normalized, "png", output)) return null
        ClipboardImage(output.toByteArray(), Size(width.toFloat(), height.toFloat()))
    }
}

// A locked or inaccessible clipboard, and unsupported or corrupt data, leave paste unavailable.
private inline fun <T> clipboardValue(read: () -> T): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
    null
}
