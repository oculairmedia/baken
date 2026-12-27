package ca.oculair.baken.ui.clipboard

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.Clipboard
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.datatransfer.Transferable
import kotlin.coroutines.cancellation.CancellationException

/**
 * What is on the system clipboard, as AWT transfer data, for image and file paste on the JVM.
 *
 * The AWT system clipboard only works while AWT is headful. The Linux native image runs AWT headless
 * (Tao draws its windows), so there the clipboard comes from the window's Compose [Clipboard], which
 * Nucleus' Tao scene backs with GTK and which offers images and file lists as the same flavors.
 */
interface ClipboardTransfers {
    /** The contents now, without suspending, or null when this clipboard cannot answer synchronously. */
    fun readNow(): Transferable?

    /** The contents, waiting for the clipboard owner when it must. */
    suspend fun read(): Transferable?

    companion object {
        /** AWT's system clipboard while AWT is headful, else the window's Compose clipboard. */
        fun forWindow(clipboard: Clipboard?, headless: Boolean = GraphicsEnvironment.isHeadless()): ClipboardTransfers =
            if (headless && clipboard != null) ComposeClipboardTransfers(clipboard) else AwtClipboardTransfers
    }
}

/** The AWT system clipboard: synchronous, and only usable while AWT is headful. */
object AwtClipboardTransfers : ClipboardTransfers {
    override fun readNow(): Transferable? =
        runCatching { Toolkit.getDefaultToolkit().systemClipboard.getContents(null) }.getOrNull()

    override suspend fun read(): Transferable? = readNow()
}

/** The window's Compose clipboard: reading it suspends while the clipboard owner answers. */
internal class ComposeClipboardTransfers(private val clipboard: Clipboard) : ClipboardTransfers {
    override fun readNow(): Transferable? = null

    @OptIn(ExperimentalComposeUiApi::class)
    override suspend fun read(): Transferable? = try {
        clipboard.getClipEntry()?.nativeClipEntry as? Transferable
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        // A clipboard owned by another app can refuse the read; paste then falls back to text.
        System.err.println("clipboard: could not read the clip entry: $failure")
        null
    }
}
