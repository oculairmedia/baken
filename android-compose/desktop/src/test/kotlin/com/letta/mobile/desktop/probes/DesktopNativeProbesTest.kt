package com.letta.mobile.desktop.probes

import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import java.awt.datatransfer.StringSelection
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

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

        val detail = DesktopNativeProbes.clipboardRoundTrip(clipboard)

        val match = Regex("^read (\\S*) wrote (\\S+)$").matchEntire(detail)
        assertEquals(DesktopNativeProbes.sha256("from-the-os"), match?.groupValues?.get(1))
        assertFalse(detail.contains("from-the-os"), "clipboard text must never reach the report")
        assertEquals((clipboard.entry?.nativeClipEntry as StringSelection).getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor), match?.groupValues?.get(2))
    }

    @Test
    fun `a clipboard that drops writes fails the probe`() = runBlocking {
        val dropping = object : Clipboard {
            override suspend fun getClipEntry(): ClipEntry? = null

            override suspend fun setClipEntry(clipEntry: ClipEntry?) = Unit
        }

        val result = DesktopNativeProbes.probe("clipboard-text") { DesktopNativeProbes.clipboardRoundTrip(dropping) }

        assertFalse(result.passed)
        assertTrue(result.detail.startsWith("java.lang.IllegalStateException"), result.detail)
    }

    @Test
    fun `the report lists each probe and ends with done`() {
        val file = createTempDirectory("probe-report").resolve("probes.txt").toFile()
        val results = listOf(
            DesktopNativeProbeResult("secret-vault", passed = true, detail = "DpapiSecretVault"),
            DesktopNativeProbeResult("clipboard-text", passed = false, detail = "boom\nsecond line"),
        )

        DesktopNativeProbes.report(file, results)

        assertEquals(listOf("pass secret-vault DpapiSecretVault", "fail clipboard-text boom", "done"), file.readLines())
        file.parentFile.deleteRecursively()
    }
}
