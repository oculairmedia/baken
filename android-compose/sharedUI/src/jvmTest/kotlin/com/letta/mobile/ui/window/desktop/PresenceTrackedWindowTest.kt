package com.letta.mobile.ui.window.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.DpSize
import com.letta.mobile.data.node.core.DesktopPlatformSignals
import dev.nucleusframework.application.NucleusWindow
import dev.nucleusframework.application.NucleusWindowUnsafe
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The main window's presence as the core's foreground hears it, over a fake Nucleus window: the
 * shell's shows and hides, the window's `visible` parameter and the native minimize and focus.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PresenceTrackedWindowTest {
    private val native = FakeNucleusWindow()
    private val desktop = DesktopPlatformSignals(emptyFlow())

    @Test
    fun hidingToTheTrayIsBackgroundAndShowingItAgainIsForeground() = runTest {
        val window = PresenceTrackedWindow(native, visible = true)
        val heard = hear(window)

        // The shell's hide to the tray: minimize, then hide once minimized; its restore: show, then un-minimize.
        window.setMinimized(true)
        runCurrent()
        window.hide()
        runCurrent()
        window.show()
        runCurrent()
        window.setMinimized(false)
        runCurrent()

        assertEquals(listOf(true, false, true), heard)
        assertEquals(listOf("minimized true", "hide", "show", "minimized false"), native.calls)
    }

    @Test
    fun aHiddenWindowIsBackgroundUntilItIsShownOrTakesFocus() = runTest {
        val window = PresenceTrackedWindow(native, visible = true)
        val heard = hear(window)

        window.hide()
        runCurrent()
        native.focus.value = true
        runCurrent()
        native.focus.value = false
        runCurrent()
        window.show()
        runCurrent()

        assertEquals(listOf(true, false, true, false, true), heard)
    }

    @Test
    fun aHideIsBackgroundAtOnceEvenBeforeTheWindowLosesFocus() = runTest {
        native.focus.value = true
        val window = PresenceTrackedWindow(native, visible = true)
        val heard = hear(window)

        window.hide()
        runCurrent()
        native.focus.value = false
        runCurrent()
        window.show()
        runCurrent()

        assertEquals(listOf(true, false, true), heard)
    }

    @Test
    fun theVisibleParameterCountsOnlyWhenItChanges() = runTest {
        val window = PresenceTrackedWindow(native, visible = false)
        val heard = hear(window)

        window.visibilityRequested(false)
        runCurrent()
        window.visibilityRequested(true)
        runCurrent()
        window.hide()
        runCurrent()
        window.visibilityRequested(true)
        runCurrent()

        assertEquals(listOf(false, true, false), heard)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun whileComposedTheTrackedWindowIsTheMainWindowTheCoreFollows() = runComposeUiTest {
        val heard = CopyOnWriteArrayList<Boolean>()
        val collector = CoroutineScope(Dispatchers.Default)
        var composed by mutableStateOf(true)
        var visible by mutableStateOf(false)
        var returned: NucleusWindow? = null
        try {
            setContent { if (composed) returned = rememberPresenceTrackedWindow(native, visible, desktop) }
            collector.launch { desktop.signals.foreground.collect { heard += it } }
            waitUntil(timeoutMillis = TIMEOUT_MS) { heard == listOf(false) }
            visible = true
            waitUntil(timeoutMillis = TIMEOUT_MS) { heard == listOf(false, true) }
            assertIs<PresenceTrackedWindow>(returned).hide()
            waitUntil(timeoutMillis = TIMEOUT_MS) { heard == listOf(false, true, false) }

            composed = false
            waitForIdle()

            val afterLeaving = runBlocking { withTimeoutOrNull(QUIET_MS) { desktop.signals.foreground.first() } }
            assertNull(afterLeaving, "a window that left composition is still the main window")
        } finally {
            collector.cancel()
        }
    }

    /** Attaches [window] as the main window and records the foreground the core hears. */
    private fun TestScope.hear(window: PresenceTrackedWindow): List<Boolean> {
        desktop.attach(window.presence)
        val heard = mutableListOf<Boolean>()
        backgroundScope.launch { desktop.signals.foreground.collect { heard += it } }
        runCurrent()
        return heard
    }

    /** A Nucleus window that records what the shell asks of it; minimize and focus are its own flows. */
    private class FakeNucleusWindow : NucleusWindow {
        val calls = mutableListOf<String>()
        val focus = MutableStateFlow(false)
        private val minimized = MutableStateFlow(false)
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
