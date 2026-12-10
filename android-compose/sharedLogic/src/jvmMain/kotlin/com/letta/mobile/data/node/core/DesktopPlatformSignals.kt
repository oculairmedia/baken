package com.letta.mobile.data.node.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart

/**
 * What the desktop's main window reports of itself for the core's foreground: whether the shell
 * shows it ([shown] is false while it is hidden to the tray or not yet shown), whether it is
 * [minimized], and whether it has keyboard focus ([focused]). Each is a state, read from its
 * current value on.
 */
class DesktopWindowPresence(
    val shown: StateFlow<Boolean>,
    val minimized: StateFlow<Boolean>,
    val focused: StateFlow<Boolean>,
) {
    /**
     * In the foreground while shown and either not minimized or focused. A hidden window is
     * background, even while a focus flag from before the hide is still set, until it gains focus
     * again: only a window on screen takes focus.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun foreground(): Flow<Boolean> = shown.flatMapLatest { isShown ->
        if (isShown) {
            combine(minimized, focused) { minimized, focused -> focused || !minimized }
        } else {
            focused.drop(1).onStart { emit(false) }
        }
    }
}

/**
 * The desktop's [PlatformSignals] for the core node ([signals]).
 *
 * The foreground follows the main window the shell [attach]es: hidden to the tray, minimized or not
 * yet shown is background ([DesktopWindowPresence]). Nothing is reported before a window is
 * attached, a newly attached window takes over from the last, and repeats are not reported.
 *
 * Every change of [connectivity] after its first reading is a network change
 * ([networkChangesAfterFirstReading]), so the node's Iroh endpoint re-probes its paths at once
 * instead of waiting for a timeout. Unknown readings (null) are left out.
 */
class DesktopPlatformSignals(connectivity: Flow<Boolean?>) {
    private val window = MutableStateFlow<DesktopWindowPresence?>(null)

    /** What the core node hears. Each collection starts from the current window. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val signals: PlatformSignals = PlatformSignals(
        foreground = window.flatMapLatest { it?.foreground() ?: emptyFlow() }.distinctUntilChanged(),
        networkChanges = networkChangesAfterFirstReading(connectivity.filterNotNull()),
    )

    /** Makes [presence] the main window the foreground follows. */
    fun attach(presence: DesktopWindowPresence) {
        window.value = presence
    }

    /** Stops following [presence] when it is still the main window; the last foreground reported stands. */
    fun detach(presence: DesktopWindowPresence) {
        window.compareAndSet(presence, null)
    }
}
