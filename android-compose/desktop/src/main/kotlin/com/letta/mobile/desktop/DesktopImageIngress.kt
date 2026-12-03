package com.letta.mobile.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import com.letta.mobile.data.model.MessageContentPart
import com.letta.mobile.desktop.chat.DesktopImageAttachmentLoader
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal data class DesktopImageIngressConfig(
    val enabled: Boolean,
    val scope: CoroutineScope,
    val loader: DesktopImageAttachmentLoader,
    val onImage: (MessageContentPart.Image) -> Unit,
    val onError: (String) -> Unit,
)

/**
 * One window's image ingress: files dropped anywhere on the window and images pasted with
 * Ctrl/Cmd+V go to whichever chat registered a sink ([DesktopImageIngressEffect]). The window
 * root carries [dropTarget] and offers its key events to [onPreviewKeyEvent].
 *
 * The clipboard is read through [clipboard] ([DesktopClipboardContents.forWindow]); the window binds
 * its Compose clipboard once its content composes.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal class DesktopImageIngressRouter(
    var clipboard: DesktopClipboardContents = AwtClipboardContents,
) {
    private val sink: MutableState<DesktopImageIngressSink?> = mutableStateOf(null)

    /** Whether an OS drag is hovering the window, for the drop-hint overlay. */
    val dragActive: MutableState<Boolean> = mutableStateOf(false)

    fun accepts(): Boolean = sink.value != null

    fun register(next: DesktopImageIngressSink): () -> Unit {
        sink.value = next
        return { if (sink.value === next) sink.value = null }
    }

    /**
     * An image paste goes to the chat; anything else is left to the focused text field. When the
     * clipboard cannot be read without waiting (the GTK clipboard on Linux), the key event goes on to
     * the text field and an image or image file found afterwards is attached as well.
     */
    fun onPreviewKeyEvent(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown || event.key != Key.V) return false
        if (!event.isCtrlPressed && !event.isMetaPressed) return false
        val target = sink.value ?: return false
        val source = clipboard
        val now = source.readNow()
        if (now != null) return pasteImage(now, target)
        target.scope.launch { source.read()?.let { pasteImage(it, target) } }
        return false
    }

    private fun pasteImage(transferable: Transferable, target: DesktopImageIngressSink): Boolean = when {
        transferable.isDataFlavorSupported(DataFlavor.imageFlavor) -> handleClipboardImagePaste(transferable, target)
        transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor) -> handleClipboardImageFilePaste(transferable, target)
        else -> false
    }

    val dropTarget: DragAndDropTarget = object : DragAndDropTarget {
        override fun onEntered(event: DragAndDropEvent) {
            dragActive.value = true
        }

        override fun onExited(event: DragAndDropEvent) {
            dragActive.value = false
        }

        override fun onEnded(event: DragAndDropEvent) {
            dragActive.value = false
        }

        override fun onDrop(event: DragAndDropEvent): Boolean {
            dragActive.value = false
            val target = sink.value ?: return false
            handleDroppedFiles(event.awtTransferable.allFiles(), target)
            return true
        }
    }
}

/** The window's image ingress; null outside a desktop window (previews, tests). */
internal val LocalDesktopImageIngress = staticCompositionLocalOf<DesktopImageIngressRouter?> { null }

/**
 * Registers this chat as where the window's clipboard images and dropped files go while
 * [DesktopImageIngressConfig.enabled]. Returns whether an OS drag is hovering the window, for the
 * drop-hint overlay.
 */
@Composable
internal fun DesktopImageIngressEffect(config: DesktopImageIngressConfig): State<Boolean> {
    val router = LocalDesktopImageIngress.current ?: return remember { mutableStateOf(false) }
    val currentOnImage by rememberUpdatedState(config.onImage)
    val currentOnError by rememberUpdatedState(config.onError)
    val currentScope by rememberUpdatedState(config.scope)
    DisposableEffect(router, config.enabled, config.loader) {
        if (!config.enabled) return@DisposableEffect onDispose { }
        val unregister = router.register(
            DesktopImageIngressSink(
                scope = currentScope,
                loader = config.loader,
                onImage = { currentOnImage(it) },
                onError = { currentOnError(it) },
            ),
        )
        onDispose(unregister)
    }
    return router.dragActive
}
