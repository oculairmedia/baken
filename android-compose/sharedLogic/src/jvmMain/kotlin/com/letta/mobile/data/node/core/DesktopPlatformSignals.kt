package com.letta.mobile.data.node.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Tracks shell visibility and native focus for the lifetime of the main window's [scope], even
 * between node subscriptions. [shown] is the initial visibility requested by the shell.
 */
class DesktopWindowPresence(
    scope: CoroutineScope,
    shown: Boolean,
    val minimized: StateFlow<Boolean>,
    val focused: StateFlow<Boolean>,
) {
    private data class Visibility(val shown: Boolean, val hasFocus: Boolean)

    private val visibility = MutableStateFlow(Visibility(shown, shown && focused.value))

    init {
        // Observe native edges inline so a focus gain queued before hide cannot undo that hide.
        // The initial reading may still reflect focus from before a hidden launch.
        scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            focused.drop(1).collect { focus -> visibility.update { it.copy(hasFocus = focus) } }
        }
    }

    /**
     * Records each shell show or hide. Even a repeated hide clears any focus gained since the
     * previous hide, as a native show can happen without a corresponding shell request.
     */
    fun visibilityRequested(shown: Boolean) {
        visibility.value = Visibility(shown, shown && focused.value)
    }

    /** A new focus gain is evidence the window is on screen even if the shell missed its show. */
    internal fun foreground(): Flow<Boolean> = combine(visibility, minimized) { state, isMinimized ->
        state.hasFocus || (state.shown && !isMinimized)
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
