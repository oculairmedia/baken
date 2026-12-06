package com.letta.mobile.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import dev.nucleusframework.application.LocalNucleusWindow
import dev.nucleusframework.application.NucleusWindow
import dev.nucleusframework.application.withFileKitDialogSettings
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitPickerException
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.openDirectoryPicker
import io.github.vinceglb.filekit.dialogs.openFilePicker
import io.github.vinceglb.filekit.dialogs.openFileSaver
import java.io.File
import kotlinx.coroutines.launch

/** Desktop file dialogs with cancellation represented by an empty selection. */
interface DesktopFileDialogs {
    /** Opens a single-file picker. */
    suspend fun openFile(): File?

    /** Opens a directory picker with the caller's title. */
    suspend fun openDirectory(title: String): File?

    /** Opens a save dialog with a suggested name and default extension. */
    suspend fun saveFile(suggestedName: String, extension: String): File?
}

private class FileKitDesktopFileDialogs(private val window: NucleusWindow?) : DesktopFileDialogs, WindowImagePicker {
    override suspend fun openFile(): File? = dialog("Install plugin package") { settings ->
        FileKit.openFilePicker(dialogSettings = settings)?.file
    }

    override suspend fun openDirectory(title: String): File? = pickerOrNull {
        dialog(title) { settings -> FileKit.openDirectoryPicker(dialogSettings = settings)?.file }
    }

    override suspend fun saveFile(suggestedName: String, extension: String): File? = dialog("Save transcript") { settings ->
        FileKit.openFileSaver(suggestedName = suggestedName, defaultExtension = extension, dialogSettings = settings)?.file
    }

    override suspend fun pickImages(maxItems: Int): List<PlatformFile>? = pickerOrNull {
        dialog("Choose images") { settings ->
            FileKit.openFilePicker(type = FileKitType.Image, mode = FileKitMode.Multiple(maxItems = maxItems), dialogSettings = settings)
        }
    }

    private suspend fun <T> dialog(title: String, open: suspend (FileKitDialogSettings) -> T): T {
        val settings = FileKitDialogSettings(title = title)
        return if (window == null) open(settings) else window.withFileKitDialogSettings(settings, open)
    }

    // Match FileKit's launcher defaults for optional directory and image selection.
    private suspend fun <T> pickerOrNull(block: suspend () -> T?): T? = try {
        block()
    } catch (_: FileKitPickerException) {
        null
    }
}

private val LocalDesktopFileDialogs = staticCompositionLocalOf<DesktopFileDialogs> { FileKitDesktopFileDialogs(window = null) }

/** Supplies the window that owns all file and image pickers launched by its workspace. */
@Composable
internal fun ProvideDesktopFileDialogs(content: @Composable () -> Unit) {
    val window = LocalNucleusWindow.current
    val dialogs = remember(window) { FileKitDesktopFileDialogs(window) }
    CompositionLocalProvider(LocalDesktopFileDialogs provides dialogs, LocalWindowImagePicker provides dialogs, content = content)
}

/** Captures the owning file dialog port for a non-composable action such as Save Transcript. */
@Composable
fun rememberDesktopFileDialogs(): DesktopFileDialogs = LocalDesktopFileDialogs.current

/** Opens a directory picker and forwards the chosen directory while the caller is mounted. */
@Composable
fun rememberDesktopDirectoryPicker(title: String, onSelected: (File) -> Unit): () -> Unit {
    val dialogs = rememberDesktopFileDialogs()
    val scope = rememberCoroutineScope()
    val latest = rememberUpdatedState(onSelected)
    return remember<() -> Unit>(dialogs, scope, title) {
        { scope.launch { dialogs.openDirectory(title)?.let { latest.value(it) } } }
    }
}
