package com.letta.mobile.desktop.probes

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import com.letta.mobile.data.smoke.NativeProbeRun
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

@OptIn(ExperimentalComposeUiApi::class)
class DesktopNativeProbesTest {
    private class MemoryClipboard(var entry: ClipEntry?) : Clipboard {
        override suspend fun getClipEntry(): ClipEntry? = entry

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            entry = clipEntry
        }
    }

    @Test
    fun `the clipboard probe reports a digest of what it read and the token it wrote`() = runBlocking {
        val clipboard = MemoryClipboard(ClipEntry(StringSelection("from-the-os")))

        val detail = DesktopNativeProbes(clipboard).clipboardRoundTrip()

        val match = Regex("""^read (\S*) wrote (\S+)$""").matchEntire(detail)
        assertEquals(NativeProbeRun.digest("from-the-os"), match?.groupValues?.get(1))
        assertFalse(detail.contains("from-the-os"), "clipboard text must never reach the report")
        assertEquals(
            (clipboard.entry?.nativeClipEntry as StringSelection).getTransferData(DataFlavor.stringFlavor),
            match?.groupValues?.get(2),
        )
    }

    @Test
    fun `a clipboard that drops writes fails the probe`() = runBlocking {
        val dropping = object : Clipboard {
            override suspend fun getClipEntry(): ClipEntry? = null

            override suspend fun setClipEntry(clipEntry: ClipEntry?) = Unit
        }

        val result = NativeProbeRun.probe("clipboard-text", DesktopNativeProbes(dropping).probes().getValue("clipboard-text"))

        assertFalse(result.passed)
        assertTrue(result.detail.startsWith("java.lang.IllegalStateException"), result.detail)
    }
}
