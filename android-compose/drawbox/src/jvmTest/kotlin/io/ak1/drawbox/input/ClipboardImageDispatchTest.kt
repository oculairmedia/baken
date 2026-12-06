package io.ak1.drawbox.input

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import java.awt.HeadlessException
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalComposeUiApi::class)
class ClipboardImageDispatchTest {
    @Test
    fun headlessPasteReadsImagesFromTheWindowClipboard() = runTest {
        val canvasThread = Thread.currentThread()
        val window = FakeClipboard {
            assertSame(canvasThread, Thread.currentThread())
            ClipEntry(clipboardImage(3, 2))
        }

        val image = assertNotNull(readJvmClipboardImage(window, systemContents = null))

        assertSame(canvasThread, Thread.currentThread())
        assertEquals(Size(3f, 2f), image.intrinsicSize)
        assertEquals(0xff13579b.toInt(), ImageIO.read(image.bytes.inputStream()).getRGB(0, 0))
    }

    @Test
    fun headfulPasteCanReadAnInMemoryAwtTransfer() = runTest {
        val window = FakeClipboard { null }
        val image = assertNotNull(readJvmClipboardImage(window) { clipboardImage(2, 4) })
        assertEquals(Size(2f, 4f), image.intrinsicSize)
    }

    @Test
    fun headlessAwtFailureAndAnEmptyWindowAreSafe() = runTest {
        val window = FakeClipboard { null }
        assertNull(readJvmClipboardImage(window) { throw HeadlessException() })
        assertNull(readJvmClipboardImage(FakeClipboard { null }, systemContents = null))
    }

    @Test
    fun cancellingThePasteScopePreventsDeliveryAfterAWindowRead() = runTest {
        val reading = CompletableDeferred<Unit>()
        val clipboardOwnerReply = CompletableDeferred<ClipEntry>()
        val window = FakeClipboard {
            reading.complete(Unit)
            clipboardOwnerReply.await()
        }
        var delivered = false
        val paste = launch {
            readJvmClipboardImage(window, systemContents = null)
            delivered = true
        }
        reading.await()
        paste.cancel()
        clipboardOwnerReply.complete(ClipEntry(clipboardImage(1, 1)))
        paste.join()

        assertFalse(delivered)
    }

    private class FakeClipboard(private val read: suspend () -> ClipEntry?) : Clipboard {
        override val nativeClipboard get() = error("Image paste uses the clip entry")

        override suspend fun getClipEntry(): ClipEntry? = read()

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            error("Image paste reads the clipboard")
        }
    }

    private fun clipboardImage(width: Int, height: Int): Transferable = object : Transferable {
        private val pixels = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).apply {
            setRGB(0, 0, 0xff13579b.toInt())
        }

        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)

        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor

        override fun getTransferData(flavor: DataFlavor): Any = pixels
    }
}
