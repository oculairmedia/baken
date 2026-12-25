package ca.oculair.baken.ui.chat.surface.composer.chatbar

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

internal val LocalKeyboardLanding = staticCompositionLocalOf<State<Float?>?> { null }

@Composable
internal fun State<Float?>?.isTracking(): Boolean = remember(this) {
    derivedStateOf { this@isTracking?.value != null }
}.value

/** Retain the source across cancellation (the target flips) and the last frame (Android clears both endpoints). */
@Composable
internal fun keyboardLanding(
    focused: Boolean,
    draft: Boolean,
    supplied: WindowInsets?,
    reduced: Boolean,
): State<Float?>? {
    val endpoints = LocalImeEndpoints.current ?: platformImeEndpoints() ?: return null
    val ime = supplied ?: WindowInsets.ime
    val density = LocalDensity.current
    val frame = rememberUpdatedState(ImeFrame(ime, endpoints, density))
    return rememberLanding(frame, focused, draft, reduced)
}

@Composable
private fun rememberLanding(frame: State<ImeFrame>, focused: Boolean, draft: Boolean, reduced: Boolean): State<Float?> {
    var armed by remember { mutableStateOf(false) }
    var closingFrom by remember { mutableStateOf(0) }
    val engaged = focused || draft
    LaunchedEffect(focused, engaged) {
        snapshotFlow { frame.value.signal() }.collect { (up, source) ->
            armed = when {
                up -> armed || engaged
                else -> armed && focused
            }
            if (source >= 0) closingFrom = source
        }
    }
    return remember(focused, draft, reduced) {
        derivedStateOf {
            if (armed && !draft) frame.value.share(closingFrom, focused, reduced) else null
        }
    }
}

private class ImeFrame(val ime: WindowInsets, val endpoints: ImeEndpoints, val density: Density) {
    private val height get() = ime.getBottom(density)
    private val source get() = endpoints.source.getBottom(density)
    private val target get() = endpoints.target.getBottom(density)

    // A negative source keeps the close in charge until a reversal has finished.
    fun signal(): Pair<Boolean, Int> {
        val start = when {
            height == 0 -> 0
            target == 0 -> source
            height < target -> -1
            else -> 0
        }
        return (height > 0) to start
    }

    fun share(previous: Int, focused: Boolean, reduced: Boolean): Float? {
        if (height == 0) return 0f
        val full = if (target == 0) maxOf(source, previous) else previous
        if (full == 0 || height >= full) return if (focused) null else 1f
        return if (reduced) 1f else height.toFloat() / full
    }
}
