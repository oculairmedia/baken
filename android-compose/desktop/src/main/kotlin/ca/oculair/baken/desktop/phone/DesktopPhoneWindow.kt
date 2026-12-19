package ca.oculair.baken.desktop.phone

import androidx.compose.ui.ExperimentalComposeUiApi
import ca.oculair.baken.ui.window.rememberDesktopWindowState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.desktop.lifecycle.DesktopNodeLaunch
import ca.oculair.baken.desktop.activateDesktopWindow
import ca.oculair.baken.desktop.avatar.rive.RiveBridgeNative
import ca.oculair.baken.ui.window.WindowScreenshotCapture
import ca.oculair.baken.ui.window.nativeWindowScreenshotCapture
import ca.oculair.baken.ui.window.phonePreviewZoomFor
import ca.oculair.baken.ui.window.savePhonePreview
import dev.nucleusframework.application.NucleusWindow
import dev.nucleusframework.application.Window
import java.io.File
import java.io.IOException
import kotlinx.coroutines.delay

/**
 * A desktop window that is a phone: sized to [DesktopPhoneState.device] (scaled down only when the
 * monitor is too small), resizable, drawing [content] through [DesktopPhoneScreen], with the phone
 * shortcuts ([PhoneShortcut]) on its keys and its settings in the title.
 *
 * Two environment variables help scripted runs: `LETTA_PHONE_AUTOSHOT=<seconds>` saves a screenshot
 * that long after the window opens, and `LETTA_PHONE_EXIT_AFTER_SHOT=1` then closes it.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DesktopPhoneWindow(
    state: DesktopPhoneState,
    titlePrefix: String,
    onCloseRequest: () -> Unit,
    content: @Composable (NucleusWindow) -> Unit,
) {
    val initialSize = state.windowSizeFor(landscape = false)
    val windowState = rememberDesktopWindowState(initialSize.width, initialSize.height)
    val title = state.titleSummary(titlePrefix)
    Window(
        onCloseRequest = onCloseRequest,
        state = windowState,
        title = title,
        onPreviewKeyEvent = { event -> PhoneShortcut.of(event)?.let(state::apply) != null },
    ) {
        LaunchedEffect(Unit) { reportRiveBridge() }
        // The phone holds the launch's backend claim, so a later launch on that backend brings this window forward.
        LaunchedEffect(nucleusWindow) { DesktopNodeLaunch.collectRestores { activateDesktopWindow(nucleusWindow) } }
        // The window state's size is the content size on Nucleus, so the phone and its frame fit exactly.
        LaunchedEffect(state.landscape, state.deviceFrame) {
            windowState.requestSize(state.windowSizeFor(state.landscape))
        }
        LaunchedEffect(Unit) {
            delay(SHORTCUT_LIST_MILLIS)
            state.showShortcuts = false
        }
        PhoneScreenshots(title, state, titlePrefix, onCloseRequest)
        DesktopPhoneScreen(state) { content(nucleusWindow) }
    }
}

/**
 * Takes the screenshots [state] asks for (Ctrl+Shift+S) and, for scripted runs, the one
 * `LETTA_PHONE_AUTOSHOT=<seconds>` asks for, after which `LETTA_PHONE_EXIT_AFTER_SHOT=1` calls [onClose].
 */
@Composable
internal fun PhoneScreenshots(windowTitle: String, state: DesktopPhoneState, prefix: String, onClose: () -> Unit) {
    val currentTitle by rememberUpdatedState(windowTitle)
    val capture = remember { nativeWindowScreenshotCapture() }
    LaunchedEffect(state.screenshotRequests) {
        if (state.screenshotRequests == 0) return@LaunchedEffect
        val file = savePhoneScreenshot(capture, currentTitle, prefix)
        state.announce(if (file != null) "Saved ${file.name}" else "Screenshot failed")
    }
    val seconds = remember { System.getenv("LETTA_PHONE_AUTOSHOT")?.toDoubleOrNull() } ?: return
    LaunchedEffect(Unit) {
        delay((seconds * MILLIS_PER_SECOND).toLong())
        state.showShortcuts = false
        delay(SETTLE_BEFORE_SHOT_MILLIS)
        savePhoneScreenshot(capture, currentTitle, prefix)
        if (System.getenv("LETTA_PHONE_EXIT_AFTER_SHOT") == "1") onClose()
    }
}

/** The window's size for the phone's screen plus its frame, in the window's dp. */
internal fun DesktopPhoneState.windowSizeFor(landscape: Boolean): DpSize {
    val frame = if (deviceFrame) 2 * FRAME_DP else 0
    val width = device.widthDp * zoom + frame
    val height = device.heightDp * zoom + frame
    return if (landscape) DpSize(height.dp, width.dp) else DpSize(width.dp, height.dp)
}

/**
 * The phone's zoom for this monitor: 1 (one phone dp per window dp) when the phone and its window
 * chrome fit the usable screen height, else the largest step of 0.05 that does.
 */
internal fun phoneZoomFor(device: PhoneDevice): Float = phonePreviewZoomFor(device.heightDp, FRAME_DP)

/** Saves the phone preview in its existing location and reports the outcome for scripted runs. */
private suspend fun savePhoneScreenshot(
    capture: WindowScreenshotCapture,
    windowTitle: String,
    prefix: String,
): File? = try {
    capture.savePhonePreview(windowTitle, prefix, File(PHONE_PREVIEW_OUTPUT_DIR)).also { file ->
        println(if (file == null) "PHONE: screenshot failed" else "PHONE: screenshot saved to ${file.absolutePath}")
    }
} catch (failure: IOException) {
    println("PHONE: screenshot failed: ${failure.message}")
    null
}

/** Logs, loudly, when the native Rive bridge is missing: the mascots then fall back to orbs. */
internal fun reportRiveBridge() {
    if (RiveBridgeNative.AVAILABLE) {
        println("PHONE: Rive bridge loaded from ${RiveBridgeNative.PATH}")
        return
    }
    println(
        "PHONE: WARNING - rive_desktop_bridge.dll not found (looked at -Drive.bridge.path, the app resources dir and " +
            "${File("rive_desktop_bridge.dll").absolutePath}). Mascots fall back to orbs. Copy the DLL into " +
            "android-compose/desktop/ (it is git-ignored) or pass -Drive.bridge.path=<dll>.",
    )
}

/** Where screenshots go, relative to the working directory (android-compose/desktop under Gradle). */
internal const val PHONE_PREVIEW_OUTPUT_DIR = "build/phone-preview"

/** Matches DesktopPhoneScreen's frame width. */
private const val FRAME_DP = 10
private const val SHORTCUT_LIST_MILLIS = 8_000L
private const val MILLIS_PER_SECOND = 1000
private const val SETTLE_BEFORE_SHOT_MILLIS = 300L
