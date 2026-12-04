package com.letta.mobile.desktop.probes

import com.letta.mobile.data.model.DisplayNames
import com.letta.mobile.data.smoke.NativeProbeSet
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import dev.nucleusframework.core.runtime.Platform
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.openDirectoryPicker
import io.github.vinceglb.filekit.dialogs.openFilePicker
import io.github.vinceglb.filekit.dialogs.openFileSaver
import java.awt.Desktop
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.coroutineScope
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The Windows probes (none elsewhere) of the platform file dialogs (FileKit's COM `IFileOpenDialog` and
 * `IFileSaveDialog` over JNA) and of `java.awt.Desktop`. Each dialog really opens, the way the plugin
 * install, transcript export and working-directory picker open it, and is cancelled as soon as its
 * window appears: a `WM_CLOSE` to the common dialog, which it answers like the Cancel button. A
 * dialog that opens and cancels cleanly returns no file; one that throws or never appears fails.
 *
 * `Desktop.open` would open a real Explorer window, so the Desktop probe stops at what the folder
 * opener checks first: that the Desktop and its OPEN action are supported.
 */
internal object DesktopDialogProbes : NativeProbeSet {
    /** The common dialog's window class. */
    private const val DIALOG_CLASS = "#32770"
    private val APPEAR_TIMEOUT = 15.seconds
    private val POLL = 150.milliseconds

    override fun probes(): Map<String, suspend () -> String> = if (Platform.Current != Platform.Windows) emptyMap() else mapOf(
        "file-dialog-open" to suspend { cancelled { FileKit.openFilePicker(dialogSettings = settings("open")) } },
        "file-dialog-save" to suspend {
            cancelled { FileKit.openFileSaver(suggestedName = "probe", extension = "md", dialogSettings = settings("save")) }
        },
        "file-dialog-directory" to suspend { cancelled { FileKit.openDirectoryPicker(dialogSettings = settings("directory")) } },
        "awt-desktop-open" to suspend {
            check(Desktop.isDesktopSupported()) { "no java.awt.Desktop" }
            check(Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) { "Desktop OPEN unsupported" }
            "OPEN supported"
        },
    )

    private fun settings(kind: String) = FileKitDialogSettings(title = "${DisplayNames.PRODUCT} native probe: $kind")

    /** Runs [open] while closing the first common dialog this process shows; passes when it returns nothing. */
    private suspend fun <T> cancelled(open: suspend () -> T?): String = coroutineScope {
        val closed = AtomicBoolean(false)
        val closer = launch(Dispatchers.IO) {
            withTimeout(APPEAR_TIMEOUT) {
                while (true) {
                    val dialog = ownDialog()
                    if (dialog != null) {
                        User32.INSTANCE.PostMessage(dialog, WinUser.WM_CLOSE, null, null)
                        closed.set(true)
                        return@withTimeout
                    }
                    delay(POLL)
                }
            }
        }
        val result = withContext(Dispatchers.IO) { withTimeout(APPEAR_TIMEOUT * 2) { open() } }
        closer.cancel()
        check(closed.get()) { "no dialog window appeared" }
        check(result == null) { "the cancelled dialog returned a file" }
        "opened and cancelled"
    }

    /** A visible common dialog owned by this process, found without an enumeration callback. */
    private fun ownDialog(): WinDef.HWND? {
        val pid = ProcessHandle.current().pid()
        var hwnd: WinDef.HWND? = null
        while (true) {
            hwnd = User32.INSTANCE.FindWindowEx(null, hwnd, DIALOG_CLASS, null) ?: return null
            val owner = IntByReference()
            User32.INSTANCE.GetWindowThreadProcessId(hwnd, owner)
            if (owner.value.toLong() == pid && User32.INSTANCE.IsWindowVisible(hwnd)) return hwnd
        }
    }
}
