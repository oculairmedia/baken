package com.letta.mobile.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.Clipboard
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.datatransfer.Transferable
import kotlin.coroutines.cancellation.CancellationException

/**
 * Where the desktop app reads what is on the system clipboard, as AWT transfer data, for image and
 * file paste.
 *
 * The AWT system clipboard only works while AWT is headful. The Linux native image runs AWT headless
 * (Tao draws its windows), so there the clipboard comes from the window's Compose [Clipboard], which
 * Nucleus' Tao scene backs with GTK and which offers images and file lists as the same flavors.
 */
internal interface DesktopClipboardContents {
    /** The contents now, without suspending, or null when this clipboard cannot answer synchronously. */
    fun readNow(): Transferable?

    /** The contents, waiting for the clipboard owner when it must. */
    suspend fun read(): Transferable?

    companion object {
        /** AWT's system clipboard while AWT is headful, else the window's Compose clipboard. */
        fun forWindow(clipboard: Clipboard?, headless: Boolean = GraphicsEnvironment.isHeadless()): DesktopClipboardContents =
            if (headless && clipboard != null) ComposeClipboardContents(clipboard) else AwtClipboardContents
    }
}

/** The AWT system clipboard: synchronous, and only usable while AWT is headful. */
internal object AwtClipboardContents : DesktopClipboardContents {
    override fun readNow(): Transferable? =
        runCatching { Toolkit.getDefaultToolkit().systemClipboard.getContents(null) }.getOrNull()

    override suspend fun read(): Transferable? = readNow()
}

/** The window's Compose clipboard: reading it suspends while the clipboard owner answers. */
internal class ComposeClipboardContents(private val clipboard: Clipboard) : DesktopClipboardContents {
    override fun readNow(): Transferable? = null

    @OptIn(ExperimentalComposeUiApi::class)
    override suspend fun read(): Transferable? = try {
        clipboard.getClipEntry()?.nativeClipEntry as? Transferable
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        null
    }
}
