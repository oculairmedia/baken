package com.letta.mobile.ui.devfixtures

import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.DpSize
import dev.nucleusframework.application.NucleusWindow
import dev.nucleusframework.application.NucleusWindowUnsafe
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A Nucleus window for tests, with no native window behind it: it records what the shell asks of
 * it ([calls]), and its focus and minimize are states a test sets ([focus], [minimized]). A focus
 * request alone does not focus it: focus stays the platform's to grant.
 */
class FakeNucleusWindow : NucleusWindow {
    /** Every show, hide, minimize and raise asked of the window, in order. */
    val calls = CopyOnWriteArrayList<String>()

    /** Whether the platform reports the window focused. */
    val focus = MutableStateFlow(false)

    /** Whether the platform reports the window minimized; [setMinimized] sets it too. */
    val minimized = MutableStateFlow(false)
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
