package ca.oculair.baken.ui.window

import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.openDirectoryPicker
import io.github.vinceglb.filekit.dialogs.openFilePicker
import io.github.vinceglb.filekit.dialogs.openFileSaver
import java.io.File
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32

/** Desktop file dialogs with cancellation represented by an empty selection. */
interface DesktopFileDialogs {
    /** Opens a single-file picker. */
    suspend fun openFile(): File?

    /** Opens a directory picker with the caller's title. */
    suspend fun openDirectory(title: String): File?

    /** Opens a save dialog with a suggested name and default extension. */
    suspend fun saveFile(suggestedName: String, extension: String): File?
}

private class FileKitDesktopFileDialogs(
    private val window: NucleusWindow?,
    private val onFailure: () -> Unit = {},
) : DesktopFileDialogs, WindowImagePicker {
    override suspend fun openFile(): File? = dialog("Install plugin package") { settings ->
        FileKit.openFilePicker(dialogSettings = settings)?.file
    }

    override suspend fun openDirectory(title: String): File? = dialog(title) { settings ->
        FileKit.openDirectoryPicker(dialogSettings = settings)?.file
    }

    override suspend fun saveFile(suggestedName: String, extension: String): File? = dialog("Save transcript") { settings ->
        FileKit.openFileSaver(suggestedName = suggestedName, defaultExtension = extension, dialogSettings = settings)?.file
    }

    override suspend fun pickImages(maxItems: Int): List<PlatformFile>? = dialog("Choose images") { settings ->
        FileKit.openFilePicker(type = FileKitType.Image, mode = FileKitMode.Multiple(maxItems = maxItems), dialogSettings = settings)
    }

    private suspend fun <T> dialog(title: String, open: suspend (FileKitDialogSettings) -> T?): T? = fileDialogResult(onFailure) {
        if (!useNativePopupLayers()) requireFileChooserPortal() // the same rule: a native Wayland window
        val settings = FileKitDialogSettings(title = title)
        if (window == null) open(settings) else window.withFileKitDialogSettings(settings, open)
    }
}

// FileKit falls back to AWT without a portal, but AWT cannot own a Wayland dialog.
private suspend fun requireFileChooserPortal() = withContext(Dispatchers.IO) {
    DBusConnectionBuilder.forSessionBus().build().use { bus ->
        val portal = bus.getRemoteObject("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop", Properties::class.java)
        portal.Get<UInt32>("org.freedesktop.portal.FileChooser", "version")
    }
}

internal suspend fun <T> fileDialogResult(onFailure: () -> Unit, open: suspend () -> T?): T? = runCatching {
    open()
}.getOrElse { failure ->
    if (failure !is Exception || failure is CancellationException) throw failure
    // Platform and portal exceptions can escape FileKit unwrapped and otherwise terminate the scene.
    Logger.getLogger("DesktopFileDialogs").warning("dialog.failed: ${failure.javaClass.simpleName}")
    onFailure()
    null
}

private val LocalDesktopFileDialogs = staticCompositionLocalOf<DesktopFileDialogs> { FileKitDesktopFileDialogs(window = null) }

/** Supplies the window that owns all file and image pickers launched by its workspace. */
@Composable
internal fun ProvideDesktopFileDialogs(content: @Composable () -> Unit) {
    val window = LocalNucleusWindow.current
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val dialogs = remember(window) {
        FileKitDesktopFileDialogs(window) {
            scope.launch { messages.showSnackbar("Could not open the file dialog. Check your desktop file picker and try again.") }
        }
    }
    CompositionLocalProvider(LocalDesktopFileDialogs provides dialogs, LocalWindowImagePicker provides dialogs) {
        content()
        SnackbarHost(messages)
    }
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
