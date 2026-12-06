package io.ak1.drawbox.input

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import dev.nucleusframework.window.ExperimentalNucleusApi
import dev.nucleusframework.window.tao.taoPayload
import dev.nucleusframework.window.tao.workspace.positionInWindowPx
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class, ExperimentalNucleusApi::class)
@Composable
actual fun Modifier.imageDragAndDropTarget(
    onImagesDropped: (drops: List<DroppedImage>) -> Unit,
): Modifier {
    val scope = rememberCoroutineScope()
    val density = rememberUpdatedState(LocalDensity.current.density)
    val latestOnImagesDropped = rememberUpdatedState(onImagesDropped)
    val layout = remember { DropLayout() }
    val target = remember {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean {
                val coordinates = layout.coordinates?.takeIf { it.isAttached } ?: return false
                val location = event.positionInWindowPx()
                if (!location.isSpecified) return false
                val payload = event.taoPayload
                val files = payload?.files?.take(MAX_DROPPED_FILES)?.map(::File)
                    ?: event.awtTransferable.droppedFiles()
                if (files.isEmpty()) return false

                val windowPosition = location.toWindowDropPixels(density.value, isTao = payload != null)
                val dropPosition = coordinates.windowToLocal(windowPosition)
                scope.launch {
                    val drops = withContext(Dispatchers.IO) {
                        files.mapNotNull { file -> file.toDroppedImage(dropPosition) }
                    }
                    if (drops.isNotEmpty()) latestOnImagesDropped.value(drops)
                }
                return true
            }
        }
    }
    return this
        .onGloballyPositioned { layout.coordinates = it }
        .dragAndDropTarget(
            shouldStartDragAndDrop = { event ->
                val payload = event.taoPayload
                if (payload != null) {
                    acceptsTaoFileOffer(payload.files, payload.text, payload.uris)
                } else {
                    event.awtTransferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
                }
            },
            target = target,
        )
}

private class DropLayout(var coordinates: LayoutCoordinates? = null)

// Tao's synthetic drop event already reports physical pixels. AWT reports logical coordinates.
internal fun Offset.toWindowDropPixels(density: Float, isTao: Boolean): Offset =
    if (isTao) this else this * density

// Windows can deliver an empty hover before it resolves the file list. Accept provisionally and
// read the completed file payload on drop. Known text and link offers belong to other targets.
internal fun acceptsTaoFileOffer(files: List<String>, text: String?, uris: List<String>): Boolean =
    files.isNotEmpty() || (text == null && uris.isEmpty())

private fun Transferable.droppedFiles(): List<File> {
    val flavor = DataFlavor.javaFileListFlavor
    if (!isDataFlavorSupported(flavor)) return emptyList()
    val files = runCatching { getTransferData(flavor) as? List<*> }.getOrNull() ?: return emptyList()
    return files.asSequence().filterIsInstance<File>().take(MAX_DROPPED_FILES).toList()
}

/**
 * Read the file's bytes and its intrinsic dimensions (from the image header only; the host
 * decodes the pixels once, when it prepares the image). Returns null for a file that is too large
 * or isn't an image ImageIO can read — the user dragging a PDF or a folder onto the canvas
 * shouldn't crash, just skip.
 */
private fun File.toDroppedImage(dropPos: Offset): DroppedImage? {
    if (!isFile || length() > MAX_DROPPED_FILE_BYTES) return null
    val bytes = try {
        readBytes()
    } catch (e: Exception) {
        return null
    }
    val size = imageSize(bytes) ?: return null
    return DroppedImage(bytes = bytes, intrinsicSize = size, dropPositionScreen = dropPos)
}

private fun imageSize(bytes: ByteArray): Size? = try {
    ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { stream ->
        val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: return null
        try {
            reader.input = stream
            Size(reader.getWidth(0).toFloat(), reader.getHeight(0).toFloat())
        } finally {
            reader.dispose()
        }
    }
} catch (e: Exception) {
    null
}

private const val MAX_DROPPED_FILES = 20
private const val MAX_DROPPED_FILE_BYTES = 50L * 1024 * 1024
