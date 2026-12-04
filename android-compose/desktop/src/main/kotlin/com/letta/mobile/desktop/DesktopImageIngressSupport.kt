package com.letta.mobile.desktop

import com.letta.mobile.data.attachment.ImageIngressPolicy
import com.letta.mobile.data.model.MessageContentPart
import com.letta.mobile.desktop.chat.DesktopImageAttachmentLoader
import com.letta.mobile.ui.chat.surface.composer.composerAttachFailedMessage
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch


/** Callbacks + loader shared by clipboard paste and file-drop image ingress. */
internal data class DesktopImageIngressSink(
    val scope: CoroutineScope,
    val loader: DesktopImageAttachmentLoader,
    val onImage: (MessageContentPart.Image) -> Unit,
    val onError: (String) -> Unit,
) {
    /** Attaches the loaded image, or reports the composer's shared "Could not attach that image" error. */
    fun launchLoad(block: suspend DesktopImageAttachmentLoader.() -> MessageContentPart.Image?) {
        scope.launch {
            val result = runCatching { loader.block() }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val image = result.getOrNull()
            if (image != null) onImage(image) else onError(composerAttachFailedMessage(result.exceptionOrNull()?.message))
        }
    }
}

internal fun java.awt.Image.toBufferedImage(): BufferedImage? {
    if (this is BufferedImage) return this
    val imageWidth = getWidth(null).takeIf { it > 0 } ?: return null
    val imageHeight = getHeight(null).takeIf { it > 0 } ?: return null
    return BufferedImage(imageWidth, imageHeight, BufferedImage.TYPE_INT_ARGB).also { target ->
        target.createGraphics().use { graphics -> graphics.drawImage(this, 0, 0, null) }
    }
}

private inline fun <T : java.awt.Graphics> T.use(block: (T) -> Unit) {
    try {
        block(this)
    } finally {
        dispose()
    }
}

@Suppress("UNCHECKED_CAST")
internal fun Transferable.allFiles(): List<File> =
    runCatching { getTransferData(DataFlavor.javaFileListFlavor) as? List<File> }
        .getOrNull()
        .orEmpty()
        .filter { it.isFile }

internal fun File.isImageFile(): Boolean = ImageIngressPolicy.isSupportedExtension(extension)

internal fun Transferable.imageFiles(): List<File> = allFiles().filter { it.isImageFile() }

internal fun handleClipboardImagePaste(
    transferable: Transferable,
    sink: DesktopImageIngressSink,
): Boolean {
    val rawImage = runCatching {
        transferable.getTransferData(DataFlavor.imageFlavor) as? java.awt.Image
    }.getOrNull() ?: return false
    val image = rawImage.toBufferedImage() ?: return false
    sink.launchLoad { load(image) }
    return true
}

internal fun handleClipboardImageFilePaste(
    transferable: Transferable,
    sink: DesktopImageIngressSink,
): Boolean {
    val paths = transferable.imageFiles().take(ImageIngressPolicy.MAX_FILES).map { it.toPath() }
    if (paths.isEmpty()) return false
    paths.forEach { path -> sink.launchLoad { load(path) } }
    return true
}

/** Attaches the image files among [files] (up to the policy's count), or says why nothing could be. */
internal fun handleDroppedFiles(files: List<File>, sink: DesktopImageIngressSink) {
    val paths = files.filter { it.isImageFile() }
        .take(ImageIngressPolicy.MAX_FILES)
        .map { it.toPath() }
    when {
        paths.isNotEmpty() -> paths.forEach { path -> sink.launchLoad { load(path) } }
        // Give feedback instead of a silent dead drop.
        files.isNotEmpty() -> sink.onError(
            "Only images can be attached for now (${ImageIngressPolicy.supportedFormatsLabel()}).",
        )
        else -> sink.onError("Nothing attachable in that drop — try image files.")
    }
}
