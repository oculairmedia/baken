package com.letta.mobile.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class DesktopClipboardContentsTest {
    private val image = object : Transferable {
        val pixels = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)

        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)

        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor

        override fun getTransferData(flavor: DataFlavor): Any = pixels
    }

    private class FakeClipboard(var entry: ClipEntry?) : Clipboard {
        override suspend fun getClipEntry(): ClipEntry? = entry

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            entry = clipEntry
        }

        override val nativeClipboard: java.awt.datatransfer.Clipboard = java.awt.datatransfer.Clipboard("fake")
    }

    @Test
    fun headlessAwtReadsTheWindowClipboard() {
        val contents = DesktopClipboardContents.forWindow(FakeClipboard(null), headless = true)
        assertTrue(contents is ComposeClipboardContents, "a headless AWT (the Linux native image) has no system clipboard")
    }

    @Test
    fun headfulAwtKeepsTheSynchronousSystemClipboard() {
        assertSame(AwtClipboardContents, DesktopClipboardContents.forWindow(FakeClipboard(null), headless = false))
        assertSame(AwtClipboardContents, DesktopClipboardContents.forWindow(null, headless = true))
    }

    @Test
    fun theWindowClipboardHandsOverItsImageFlavor() = runTest {
        val contents = ComposeClipboardContents(FakeClipboard(ClipEntry(image)))
        assertNull(contents.readNow(), "the GTK clipboard is never read on the key event itself")
        val read = contents.read()
        assertTrue(read?.isDataFlavorSupported(DataFlavor.imageFlavor) == true)
    }

    @Test
    fun anEmptyWindowClipboardReadsAsNothing() = runTest {
        assertNull(ComposeClipboardContents(FakeClipboard(null)).read())
    }
}
