package ca.oculair.baken.ui.scroll

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.horizontalScroll as foundationHorizontal
import androidx.compose.foundation.verticalScroll as foundationVertical
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import ca.oculair.baken.ui.theme.tokens.LocalLettaReducedMotion
import kotlin.math.abs

internal val LocalWheel = staticCompositionLocalOf<WheelBurst?> { null }

internal fun Modifier.verticalScroll(state: ScrollState): Modifier = composed {
    foundationVertical(state, flingBehavior = rememberListFling())
}

internal fun Modifier.horizontalScroll(state: ScrollState): Modifier = composed {
    foundationHorizontal(state, flingBehavior = rememberListFling())
}

@Composable
internal fun rememberListFling(): FlingBehavior {
    val decay = ScrollableDefaults.flingBehavior()
    val wheel = LocalWheel.current ?: return decay
    val reduced = LocalLettaReducedMotion.current
    return remember(decay, wheel, reduced) { WheelFling(decay, wheel, reduced) }
}

// Foundation skips its default marker for mouse wheels. Keep its decay and nested scroll scope.
private class WheelFling(
    private val decay: FlingBehavior,
    private val wheel: WheelBurst,
    private val reduced: Boolean,
) : FlingBehavior {
    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
        val velocity = wheel.launchVelocity(initialVelocity, reduced)
        if (velocity == 0f) return 0f
        val version = wheel.version
        val source = this
        val guarded = object : ScrollScope {
            override fun scrollBy(pixels: Float): Float = if (version == wheel.version) source.scrollBy(pixels) else 0f
        }
        return with(decay) { guarded.performFling(velocity) }
    }
}

// Tune together on the Surface (Hyprland scroll_factor 0.4). Velocity is in Compose pixels/sec.
private const val MIN_SPEED = 240f
private const val GAIN = 1f
private const val MAX_GAP_MS = 32L
private const val MIN_SAMPLES = 3
private const val MIN_END_RATE = 4f // wheel units/sec, independent of the viewport size

internal class WheelBurst(private val log: ((String) -> Unit)? = null) {
    var version = 0L
        private set
    private var count = 0
    private var fractional = 0
    private var consecutive = 0
    private var last = 0L
    private var gap = 0L
    private var endRate = 0f
    private var zoom = false
    private var touch = false

    fun interrupt(isTouch: Boolean = false) {
        version++
        touch = isTouch
        count = 0
        fractional = 0
        consecutive = 0
    }

    fun record(time: Long, delta: Float, ctrl: Boolean) {
        if (delta == 0f) return
        if (time - last !in 0..MAX_GAP_MS) interrupt()
        touch = false
        version++
        gap = if (count == 0) 0 else time - last
        last = time
        count++
        zoom = ctrl
        val fine = delta % 1f != 0f
        if (fine) fractional++
        consecutive = if (fine && !ctrl) consecutive + 1 else 0
        endRate = abs(delta) * 1000 / gap.coerceAtLeast(1)
    }

    fun launchVelocity(speed: Float, reduced: Boolean): Float {
        if (touch) return speed
        val reason = when {
            reduced -> "reduced"
            zoom -> "zoom"
            consecutive < MIN_SAMPLES -> "wheel-or-interrupted"
            endRate < MIN_END_RATE || abs(speed) < MIN_SPEED -> "slow"
            else -> "glide"
        }
        log?.invoke("events=$count fractional=$fractional/$count gapMs=$gap speed=$speed endRate=$endRate reason=$reason")
        consecutive = 0
        return if (reason == "glide") speed * GAIN else 0f
    }
}
