package ca.oculair.baken.ui.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.nucleusframework.application.NucleusDecoratedWindowScope

/** Whether decoration may move in this window: it is [visible], not minimized, and the one in use. */
@Composable
fun NucleusDecoratedWindowScope.decorationActive(visible: Boolean): Boolean {
    val minimized by nucleusWindow.minimizedFlow.collectAsState()
    val focused by nucleusWindow.focusFlow.collectAsState()
    reportActivity(visible, minimized, focused)
    return visible && !minimized && focused
}
