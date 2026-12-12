package com.letta.mobile.ui.window.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.letta.mobile.data.node.core.DesktopPlatformSignals
import com.letta.mobile.data.node.core.DesktopWindowPresence
import dev.nucleusframework.application.NucleusWindow
import kotlinx.coroutines.CoroutineScope

/**
 * [window] as the shell drives it, with its [presence] for the core's foreground. Nucleus reports
 * minimize and focus but not visibility, so the shell's shows and hides go through this window, and
 * [visibilityRequested] follows the window's `visible` parameter, whose first value is [visible].
 */
internal class PresenceTrackedWindow(
    private val window: NucleusWindow,
    visible: Boolean,
    scope: CoroutineScope,
) : NucleusWindow by window {
    private var requested = visible

    /** Whether this window is shown, minimized and focused, for [DesktopPlatformSignals.attach]. */
    val presence = DesktopWindowPresence(scope, visible, window.minimizedFlow, window.focusFlow)

    override fun show() {
        window.show()
        presence.visibilityRequested(true)
    }

    override fun hide() {
        window.hide()
        presence.visibilityRequested(false)
    }

    /** The window's `visible` parameter is now [visible]; only a change shows or hides the window. */
    fun visibilityRequested(visible: Boolean) {
        if (visible == requested) return
        requested = visible
        presence.visibilityRequested(visible)
    }
}

/**
 * [window] tracked for the core's foreground: while composed it is the main window [signals]
 * follow. [visible] is the window's `visible` parameter. Everything that shows or hides the window
 * gets the returned window, not [window]: Nucleus does not report visibility, so a show or hide
 * made on [window] itself is not seen.
 */
@Composable
fun rememberPresenceTrackedWindow(window: NucleusWindow, visible: Boolean, signals: DesktopPlatformSignals): NucleusWindow {
    val tracked = key(window) {
        val scope = rememberCoroutineScope()
        remember { PresenceTrackedWindow(window, visible, scope) }
    }
    SideEffect { tracked.visibilityRequested(visible) }
    DisposableEffect(tracked, signals) {
        signals.attach(tracked.presence)
        onDispose { signals.detach(tracked.presence) }
    }
    return tracked
}
