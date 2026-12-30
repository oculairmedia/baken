package ca.oculair.baken.ui.scroll

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import kotlin.math.abs

/** Observe wheel bursts without consuming them; enabled by hosts lacking native pan phases. */
@Composable
fun TouchpadHost(enabled: Boolean, content: @Composable () -> Unit) {
    if (!enabled) return content()
    val wheel = remember {
        if (java.lang.Boolean.getBoolean("baken.touchpad.debug")) WheelBurst(debugConfig()) { System.err.println("touchpad $it") }
        else WheelBurst()
    }
    CompositionLocalProvider(LocalWheel provides wheel) {
        val meter = remember(wheel) { WheelMeter(wheel) }
        Box(Modifier.nestedScroll(meter).observeWheel(wheel), propagateMinConstraints = true) { content() }
    }
}

private fun Modifier.observeWheel(wheel: WheelBurst): Modifier = onPreviewKeyEvent {
    wheel.interrupt()
    false
}.pointerInput(wheel) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull() ?: continue
            when (event.type) {
                PointerEventType.Press -> wheel.interrupt(change.type == PointerType.Touch)
                PointerEventType.Scroll -> {
                    val delta = change.scrollDelta
                    val dominant = if (abs(delta.x) > abs(delta.y)) delta.x else delta.y
                    val ctrl = event.keyboardModifiers.isCtrlPressed
                    if (!ctrl && wheel.subpixelTail(dominant)) change.consume()
                    wheel.record(change.uptimeMillis, dominant, ctrl)
                }
            }
        }
    }
}

private class WheelMeter(private val wheel: WheelBurst) : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source == NestedScrollSource.UserInput) wheel.measure(maxOf(abs(available.x), abs(available.y)))
        return Offset.Zero
    }
}

private fun debugConfig(): CoastConfig {
    val defaults = CoastConfig()
    fun value(key: String, fallback: Float) = System.getProperty("baken.touchpad.$key")
        ?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f } ?: fallback
    return CoastConfig(
        value("window", defaults.window.toFloat()).toLong().coerceIn(32, 500),
        value("gain", defaults.gain), value("limit", defaults.limit),
        value("friction", defaults.friction).coerceAtLeast(1f), value("minimum", defaults.minimum),
    )
}
