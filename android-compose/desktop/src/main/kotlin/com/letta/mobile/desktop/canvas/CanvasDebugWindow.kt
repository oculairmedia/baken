package com.letta.mobile.desktop.canvas

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.rememberWindowState
import com.letta.mobile.data.model.DisplayNames
import com.letta.mobile.ui.canvas.CanvasSamples
import com.letta.mobile.ui.canvas.CanvasWorkspace
import com.letta.mobile.ui.theme.tokens.desktop.DesktopWindowTokens
import dev.nucleusframework.application.Window
import dev.nucleusframework.application.nucleusApplication

/**
 * Standalone entry point for quick canvas lookdev and testing:
 * ./gradlew :desktop:runCanvas
 *
 * The pen reaches the canvas as `PointerType.Stylus` (with pressure and the eraser end) straight
 * from the Nucleus window.
 */
fun main() = nucleusApplication(enableSingleInstance = false) {
    Window(
        onCloseRequest = ::exitApplication,
        title = "${DisplayNames.PRODUCT} Canvas Workspace (Debug)",
        state = rememberWindowState(width = DesktopWindowTokens.mainWidth, height = DesktopWindowTokens.mainHeight),
    ) {
        CanvasDebugContent(onNavigateBack = null)
    }
}

/**
 * Dedicated desktop window for Canvas Workspace (P0 debug entry).
 * Launches when MERIDIAN_CANVAS_DEBUG=1.
 */
@Composable
internal fun CanvasDebugWindow(
    onClose: (() -> Unit)? = null,
) {
    var open by remember { mutableStateOf(true) }
    if (!open) return
    val close: () -> Unit = {
        open = false
        onClose?.invoke()
    }
    Window(
        onCloseRequest = close,
        title = "${DisplayNames.PRODUCT} Canvas Workspace (Debug)",
        state = rememberWindowState(width = DesktopWindowTokens.mainWidth, height = DesktopWindowTokens.mainHeight),
    ) {
        CanvasDebugContent(onNavigateBack = close)
    }
}

@Composable
private fun CanvasDebugContent(onNavigateBack: (() -> Unit)?) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(modifier = Modifier.fillMaxSize()) {
            CanvasWorkspace(
                initialJson = CanvasSamples.buildCycleJson,
                longPressDrawsSelectionBox = true,
                onNavigateBack = onNavigateBack,
            )
        }
    }
}
