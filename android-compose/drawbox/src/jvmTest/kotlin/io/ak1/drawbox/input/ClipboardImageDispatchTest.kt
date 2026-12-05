package io.ak1.drawbox.input

import androidx.compose.ui.geometry.Size
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ClipboardImageDispatchTest {
    @Test
    fun clipboardCallbackRunsOnMainDispatcher() {
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "test-compose-ui") }
        val uiDispatcher = executor.asCoroutineDispatcher()
        val uiThread = executor.submit<Thread> { Thread.currentThread() }.get(10, TimeUnit.SECONDS)
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        val previous = clipboard.getContents(null)
        val image = BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB)
        val loaded = CountDownLatch(1)
        val callbackThread = AtomicReference<Thread>()
        val callbackSize = AtomicReference<Size>()
        val callbackBytes = AtomicReference<ByteArray>()
        try {
            Dispatchers.setMain(uiDispatcher)
            clipboard.setContents(object : Transferable {
                override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
                override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
                override fun getTransferData(flavor: DataFlavor): Any = image
            }, null)

            pasteImageFromClipboard { bytes, size ->
                callbackThread.set(Thread.currentThread())
                callbackSize.set(size)
                callbackBytes.set(bytes)
                loaded.countDown()
            }

            assertTrue(loaded.await(10, TimeUnit.SECONDS), "clipboard callback was not delivered")
            assertEquals(uiThread, callbackThread.get())
            assertEquals(Size(3f, 2f), callbackSize.get())
            assertContentEquals(byteArrayOf(-119, 80, 78, 71), callbackBytes.get().take(4).toByteArray())
        } finally {
            if (previous != null) clipboard.setContents(previous, null)
            Dispatchers.resetMain()
            uiDispatcher.close()
        }
    }
}
