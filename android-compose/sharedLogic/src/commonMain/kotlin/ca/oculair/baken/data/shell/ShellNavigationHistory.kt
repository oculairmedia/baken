package ca.oculair.baken.data.shell

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Where the workspace was: its focus and, when one was open, the agent editor over it. */
data class ShellLocation(val focus: CurrentFocus, val editorRoute: String? = null)

/**
 * The workspace's back and forward history, the way a browser keeps one: leaving a location for a
 * different one puts it behind and forgets what was ahead; stepping back or forward moves the
 * current location onto the other side. Memory-only like [ShellOverlays]: a restart, a restore or a
 * change of source starts it empty, and it is never part of a focus snapshot.
 */
@Stable
class ShellNavigationHistory(private val limit: Int = DEFAULT_LIMIT) {
    private var behind by mutableStateOf(emptyList<ShellLocation>())
    private var ahead by mutableStateOf(emptyList<ShellLocation>())

    /** Whether there is somewhere to step back to. */
    val canGoBack: Boolean get() = behind.isNotEmpty()

    /** Whether a step back can be retraced. */
    val canGoForward: Boolean get() = ahead.isNotEmpty()

    /** [from] is being left for [to]; staying put records nothing. */
    fun leave(from: ShellLocation, to: ShellLocation) {
        if (from == to) return
        behind = (behind + from).takeLast(limit)
        ahead = emptyList()
    }

    /** A resume can settle back on the exact place we just left, without another leave event. */
    internal fun settled(current: ShellLocation) {
        if (behind.lastOrNull() == current) behind = behind.dropLast(1)
        if (ahead.lastOrNull() == current) ahead = ahead.dropLast(1)
    }

    /** The location before [current], which goes ahead of it; null when there is none. */
    fun back(current: ShellLocation): ShellLocation? {
        val target = behind.lastOrNull() ?: return null
        behind = behind.dropLast(1)
        ahead = (ahead + current).takeLast(limit)
        return target
    }

    /** The location [current] was stepped back from, which goes behind it; null when there is none. */
    fun forward(current: ShellLocation): ShellLocation? {
        val target = ahead.lastOrNull() ?: return null
        ahead = ahead.dropLast(1)
        behind = (behind + current).takeLast(limit)
        return target
    }

    /** Forgets both directions. */
    fun clear() {
        behind = emptyList()
        ahead = emptyList()
    }

    private companion object {
        /** Enough for any session's wandering; the oldest steps fall off first. */
        const val DEFAULT_LIMIT = 50
    }
}
