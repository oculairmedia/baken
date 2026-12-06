package com.letta.mobile.desktop

import dev.nucleusframework.application.NucleusWindow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Shows and hides the main window for the tray, the single-instance restore and deep links. */
internal class DesktopWindowActivationHandler {
    private val windowRef = AtomicReference<NucleusWindow?>()
    private val restore = com.letta.mobile.data.desktop.lifecycle.DesktopWindowRestore()
    val restoreRequested get() = restore.restoreRequested
    private val hidePending = AtomicBoolean(false)

    fun attach(window: NucleusWindow) {
        windowRef.set(window)
        restore.attach { activateDesktopWindow(window) }
    }

    fun showUserThatAppIsRunning() {
        hidePending.set(false)
        restore.show()
    }

    /**
     * Hides the window to the tray (background agents and schedules keep running; Quit stays in
     * the tray menu). The window is minimized first so the OS plays its minimize animation, and
     * leaves the screen once that finishes ([completeHides]).
     */
    fun hideWindow() {
        val window = windowRef.get() ?: return
        if (window.isMinimized) {
            window.hide()
            return
        }
        hidePending.set(true)
        window.setMinimized(true)
    }

    /** Runs for the window's lifetime: a pending hide completes each time [window] reports it is minimized. */
    suspend fun completeHides(window: NucleusWindow) {
        window.minimizedFlow.collect { minimized ->
            if (minimized && hidePending.compareAndSet(true, false)) window.hide()
        }
    }
}

/** Brings [window] back from the tray or the taskbar, in front and focused. */
internal fun activateDesktopWindow(window: NucleusWindow) {
    window.show()
    window.setMinimized(false)
    // Windows focus-stealing prevention: a raise from a background process (a toast click, while
    // the shell is foreground) degrades to a taskbar flash. A momentary always-on-top toggle puts
    // the window on top regardless, so the focus request lands on a window that is frontmost.
    window.setAlwaysOnTop(true)
    window.setAlwaysOnTop(false)
    window.toFront()
    window.requestFocus()
}
