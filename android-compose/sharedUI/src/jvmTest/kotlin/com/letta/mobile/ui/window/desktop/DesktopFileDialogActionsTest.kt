package com.letta.mobile.ui.window.desktop

import com.letta.mobile.ui.window.DesktopFileDialogs
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class DesktopFileDialogActionsTest {
    @Test
    fun transcriptSaveUsesMarkdownExtensionAndUtf8() = runTest {
        val directory = createTempDirectory().toFile()
        try {
            val saved = File(directory, "chat.md")
            val dialogs = Dialogs(saved)
            assertTrue(dialogs.saveMarkdownTranscript("chat.md", "# Café"))
            assertEquals("chat" to "md", dialogs.suggestion)
            assertEquals("# Café", saved.readText(Charsets.UTF_8))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun pluginSelectionReadsTheChosenFileAndDismissalReturnsNoFile() = runTest {
        val directory = createTempDirectory().toFile()
        try {
            val chosen = File(directory, "local-plugin.zip")
            val bytes = byteArrayOf(0, 3, -1)
            chosen.writeBytes(bytes)

            val selected = checkNotNull(Dialogs(chosen).pickDesktopPluginPackage())
            assertEquals(chosen.name, selected.name)
            assertContentEquals(bytes, selected.bytes)
            assertNull(Dialogs(null).pickDesktopPluginPackage())
            assertFalse(Dialogs(null).saveMarkdownTranscript("chat.md", ""))
        } finally {
            directory.deleteRecursively()
        }
    }

    private class Dialogs(private val chosen: File?) : DesktopFileDialogs {
        var suggestion: Pair<String, String>? = null
            private set

        override suspend fun openFile(): File? = chosen

        override suspend fun openDirectory(title: String): File? = chosen

        override suspend fun saveFile(suggestedName: String, extension: String): File? {
            suggestion = suggestedName to extension
            return chosen
        }
    }
}
