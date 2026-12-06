package com.letta.mobile.ui.chat.fontscale

import com.letta.mobile.ui.canvas.zoomFactorOrNull
import androidx.compose.runtime.MutableFloatState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.pointerInput
import com.letta.mobile.data.chat.display.ChatFontScale
import com.letta.mobile.ui.canvas.WheelZoomRegions
import kotlin.math.abs

/**
 * Resizes chat text on Ctrl/Meta + wheel and unclaimed native pinch. Store the accumulated scale
 * in [requestedScale] and use [ChatFontScale.snap] when applying or persisting it.
 */
fun Modifier.chatFontZoomGestures(zoomRegions: WheelZoomRegions, requestedScale: MutableFloatState): Modifier =
    pointerInput(zoomRegions, requestedScale) {
        awaitPointerEventScope {
            while (true) {
                val initial = awaitPointerEvent(PointerEventPass.Initial)
                if (initial.type == PointerEventType.Scroll) {
                    consumeChatFontZoom(initial, requestedScale.floatValue, zoomRegions)?.let {
                        requestedScale.floatValue = it
                    }
                }
                // Let local zoom surfaces such as the graph handle native pinch in Main.
                val final = awaitPointerEvent(PointerEventPass.Final)
                if (final.type == PointerEventType.ScaleChange) {
                    consumeChatFontZoom(final, requestedScale.floatValue, zoomRegions)?.let {
                        requestedScale.floatValue = it
                    }
                }
            }
        }
    }

internal fun consumeChatFontZoom(event: PointerEvent, current: Float, zoomRegions: WheelZoomRegions): Float? {
    val change = event.changes.firstOrNull()?.takeUnless { it.isConsumed } ?: return null
    if (zoomRegions.contains(change.position)) return null
    val next = when (event.type) {
        PointerEventType.ScaleChange -> change.zoomFactorOrNull()?.let { factor ->
            (current * factor).coerceIn(ChatFontScale.MIN, ChatFontScale.MAX)
        }
        PointerEventType.Scroll -> wheelFontScale(event, current)
        else -> null
    } ?: return null
    event.changes.forEach { it.consume() }
    return next
}

private fun wheelFontScale(event: PointerEvent, current: Float): Float? {
    val modifiers = event.keyboardModifiers
    if (!modifiers.isCtrlPressed && !modifiers.isMetaPressed) return null
    val delta = event.changes.fold(0f) { sum, pointer ->
        if (pointer.isConsumed) sum else sum + pointer.scrollDelta.y
    }
    return if (abs(delta) < WHEEL_DELTA_EPSILON) null else ChatFontScale.next(ChatFontScale.snap(current), delta)
}

private const val WHEEL_DELTA_EPSILON = 0.0001f
