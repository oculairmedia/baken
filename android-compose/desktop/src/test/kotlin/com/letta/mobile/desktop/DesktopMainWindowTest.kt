@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.DpSize
import com.letta.mobile.data.node.core.DesktopPlatformSignals
import dev.nucleusframework.application.NucleusWindow
import dev.nucleusframework.application.NucleusWindowUnsafe
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The main window's real hide-to-tray and restore paths ([DesktopWindowActivationHandler] over the
 * window [rememberDesktopMainWindow] returns) against what the core's foreground hears, over a fake
 * Nucleus window.
 */
class DesktopMainWindowTest {
    private val native = FakeNucleusWindow()
    private val platform = DesktopPlatformSignals(emptyFlow())
    private val handler = DesktopWindowActivationHandler()

    @Test
    fun hidingToTheTrayIsBackgroundUntilTheTrayRestoresTheWindow() = runComposeUiTest {
        setContent { rememberDesktopMainWindow(native, visible = true, platform, handler) }
        waitForIdle()
        assertEquals(true, foreground(), "a window shown at launch")

        // Close: minimized first, hidden once the minimize lands.
        handler.hideWindow()
        waitUntil(timeoutMillis = TIMEOUT_MS) { "hide" in native.calls }
        assertEquals(listOf("minimized true", "hide"), native.calls)
        assertEquals(false, foreground(), "hidden to the tray")

        // A hidden window is background whatever its minimize flag says.
        native.minimized.value = false
        assertEquals(false, foreground(), "hidden to the tray, the platform reporting it not minimized")

        // The tray's Show: the restore shows the window again, un-minimized, in front.
        native.calls.clear()
        handler.showUserThatAppIsRunning()
        waitForIdle()
        val restore = listOf("show", "minimized false", "toFront", "requestFocus")
        assertTrue(native.calls.containsAll(restore), "restore calls: ${native.calls}")
        assertEquals(true, foreground(), "restored from the tray, though it has not taken focus")
    }

    @Test
    fun closingAMinimizedWindowHidesItAtOnce() = runComposeUiTest {
        setContent { rememberDesktopMainWindow(native, visible = true, platform, handler) }
        waitForIdle()
        native.setMinimized(true)
        native.calls.clear()

        handler.hideWindow()
        waitForIdle()
        native.minimized.value = false

        assertEquals(listOf("hide"), native.calls)
        assertEquals(false, foreground(), "hidden to the tray from the taskbar")
    }

    @Test
    fun aWindowHiddenAtALoginLaunchIsBackgroundUntilOpenedFromTheTray() = runComposeUiTest {
        var visible by mutableStateOf(false)
        setContent { rememberDesktopMainWindow(native, visible, platform, handler) }
        waitForIdle()
        assertEquals(false, foreground(), "hidden at a login launch")

        handler.showUserThatAppIsRunning()
        visible = handler.restoreRequested.value
        waitForIdle()

        assertTrue("show" in native.calls, "restore calls: ${native.calls}")
        assertEquals(true, foreground(), "opened from the tray")
    }

    @Test
    fun aMainWindowThatLeavesCompositionIsNoLongerFollowed() = runComposeUiTest {
        var composed by mutableStateOf(true)
        setContent { if (composed) rememberDesktopMainWindow(native, visible = true, platform, handler) }
        waitForIdle()
        assertEquals(true, foreground())

        composed = false
        waitForIdle()

        assertNull(foreground(), "a window that left composition is still the main window")
    }

    /** What a node attached now hears first, or null when no main window is followed. */
    private fun foreground(): Boolean? = runBlocking { withTimeoutOrNull(QUIET_MS) { platform.signals.foreground.first() } }

    /** A Nucleus window that records what the shell asks of it; minimize and focus are its own flows. */
    private class FakeNucleusWindow : NucleusWindow {
        val calls = CopyOnWriteArrayList<String>()
        val minimized = MutableStateFlow(false)
        private val focus = MutableStateFlow(false)
        private val maximized = MutableStateFlow(false)
        private val fullscreen = MutableStateFlow(false)

        override val isFocused: Boolean get() = focus.value
        override val isMinimized: Boolean get() = minimized.value
        override val isMaximized: Boolean get() = maximized.value
        override val isFullscreen: Boolean get() = fullscreen.value
        override val focusFlow: StateFlow<Boolean> = focus
        override val minimizedFlow: StateFlow<Boolean> = minimized
        override val maximizedFlow: StateFlow<Boolean> = maximized
        override val fullscreenFlow: StateFlow<Boolean> = fullscreen
        override val unsafe: NucleusWindowUnsafe = object : NucleusWindowUnsafe {}

        override fun show() {
            calls += "show"
        }

        override fun hide() {
            calls += "hide"
        }

        override fun toFront() {
            calls += "toFront"
        }

        // Focus stays the platform's to grant: a request alone does not focus the window.
        override fun requestFocus() {
            calls += "requestFocus"
        }

        override fun setMinimized(minimized: Boolean) {
            calls += "minimized $minimized"
            this.minimized.value = minimized
        }

        override fun setMaximized(maximized: Boolean) {
            this.maximized.value = maximized
        }

        override fun setFullscreen(fullscreen: Boolean) {
            this.fullscreen.value = fullscreen
        }

        override fun setAlwaysOnTop(alwaysOnTop: Boolean) {
            calls += "alwaysOnTop $alwaysOnTop"
        }

        override fun setMinimumSize(size: DpSize?) {
            calls += "minimumSize $size"
        }

        override fun setIcon(painter: Painter?) {
            calls += "icon"
        }

        override fun close() {
            calls += "close"
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val QUIET_MS = 200L
    }
}
