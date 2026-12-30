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
        Box(Modifier.observeWheel(wheel), propagateMinConstraints = true) { content() }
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
                    wheel.record(change.uptimeMillis, dominant, ctrl)
                    awaitPointerEvent(PointerEventPass.Final)
                    wheel.pending?.invoke()
                    wheel.pending = null
                }
            }
        }
    }
}

private fun debugConfig(): CoastConfig {
    val defaults = CoastConfig()
    fun value(key: String, fallback: Float) = System.getProperty("baken.touchpad.$key")
        ?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f } ?: fallback
    return CoastConfig(
        value("window", defaults.window.toFloat()).toLong().coerceIn(32, 500),
        value("gain", defaults.gain), value("limit", defaults.limit),
        quiet = System.getProperty("baken.touchpad.quiet")?.toLongOrNull()?.coerceIn(8L, 50L) ?: defaults.quiet,
        start = CoastStart.entries.firstOrNull { it.name.lowercase() == System.getProperty("baken.touchpad.start") }
            ?: defaults.start,
        friction = value("friction", defaults.friction).coerceAtLeast(1f), minimum = value("minimum", defaults.minimum),
    )
}
