package com.letta.mobile.desktop.window

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.rememberWindowState
import com.letta.mobile.ui.window.SecondaryWindowHost
import com.letta.mobile.ui.window.SecondaryWindowSpec
import dev.nucleusframework.application.Window as NucleusWindow
import dev.nucleusframework.window.windowDragArea

/**
 * The desktop's secondary windows, as Nucleus windows (Compose's AWT windows do not run on the Tao
 * runtime). A pop-out is borderless and fixed-size, dragged by the area its content marks.
 */
internal object DesktopSecondaryWindows : SecondaryWindowHost {
    @Composable
    override fun Window(spec: SecondaryWindowSpec, onCloseRequest: () -> Unit, content: @Composable (dragArea: Modifier) -> Unit) {
        val state = rememberWindowState(width = spec.size.width, height = spec.size.height)
        NucleusWindow(onCloseRequest = onCloseRequest, state = state, title = spec.title, undecorated = spec.popOut, resizable = !spec.popOut) {
            content(if (spec.popOut) Modifier.windowDragArea() else Modifier)
        }
    }
}
