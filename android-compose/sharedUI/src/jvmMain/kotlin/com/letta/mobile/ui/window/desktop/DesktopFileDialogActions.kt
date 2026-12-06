package com.letta.mobile.ui.window.desktop

import com.letta.mobile.data.plugin.catalog.PluginPackageFile
import com.letta.mobile.ui.window.DesktopFileDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Reads the selected package, keeping one byte beyond the limit so the existing validator can report it. */
suspend fun DesktopFileDialogs.pickDesktopPluginPackage(): PluginPackageFile? {
    val file = openFile() ?: return null
    return withContext(Dispatchers.IO) {
        file.inputStream().use { input -> PluginPackageFile(file.name, input.readNBytes(MAX_PACKAGE_READ_BYTES)) }
    }
}

/** Saves a Markdown transcript with the suggested name, or returns false if the dialog was dismissed. */
suspend fun DesktopFileDialogs.saveMarkdownTranscript(fileName: String, markdown: String): Boolean {
    val file = saveFile(fileName.removeSuffix(".md"), "md") ?: return false
    withContext(Dispatchers.IO) { file.writeText(markdown, Charsets.UTF_8) }
    return true
}

private const val MAX_PACKAGE_READ_BYTES = 16 * 1024 * 1024 + 1
