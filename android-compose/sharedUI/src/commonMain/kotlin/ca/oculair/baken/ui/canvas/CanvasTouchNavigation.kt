package ca.oculair.baken.ui.canvas

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import io.ak1.drawbox.presentation.PanFling
import io.ak1.drawbox.presentation.viewmodel.DrawBoxController

/** The card under the initial down reports its selection before the board sees Main. */
internal val LocalCardPress = androidx.compose.runtime.staticCompositionLocalOf<MutableState<Boolean>?> { null }

@Composable
internal fun Modifier.cardPress(id: String, selected: Boolean, eraseMode: Boolean, onPress: (Boolean) -> Unit): Modifier {
    val card = LocalCardPress.current
    val active by rememberUpdatedState(selected)
    val press by rememberUpdatedState(onPress)
    return pointerInput(id, eraseMode, card) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val shift = currentEvent.keyboardModifiers.isShiftPressed
            val defer = down.type == PointerType.Touch && !eraseMode
            if (!defer || card == null) {
                press(shift)
            } else if (!down.isConsumed) {
                card.value = !active
                if (awaitTapUp(down, consume = false)?.isConsumed == false) press(shift)
            }
        }
    }.pointerInput(id) { detectTapGestures(onTap = {}) }
}

/** Track cards in board pixels, outside their scaled, moving layers. */
@Composable
internal fun Modifier.touchNavigation(controller: DrawBoxController, card: MutableState<Boolean>): Modifier {
    val scope = rememberCoroutineScope()
    val fling = remember(scope, controller) { PanFling(scope) { controller.panBy(it) } }
    return pointerInput(controller, card) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            fling.stop()
            card.value = false
            if (down.type != PointerType.Touch) return@awaitEachGesture
            awaitPointerEvent(PointerEventPass.Main)
            if (card.value) panWithOneFinger(down, fling) { controller.panBy(it) }
        }
    }.pointerInput(controller) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            trackPinch(controller, fling, down.isPenContact())
        }
    }
}

/** Siblings (drawing, notes and plugins) may each receive only one of the two fingers. */
private suspend fun AwaitPointerEventScope.trackPinch(controller: DrawBoxController, fling: PanFling, penFirst: Boolean) {
    var multi = false
    var previous: List<PointerInputChange> = emptyList()
    do {
        val changes = awaitPointerEvent(PointerEventPass.Initial).changes
        if (penFirst || changes.any { it.isPressedPen() }) return ignoreHand(changes)
        val fingers = changes.filter { it.isPressedFinger() }.sortedBy { it.id.value }.take(2)
        if (fingers.size >= 2) {
            pinchStep(previous, fingers, controller, fling)
            multi = true
        }
        if (multi) consumeNavigationFrame(changes, fingers.isEmpty(), fling)
        previous = fingers
    } while (changes.any { it.pressed })
}

internal fun PointerInputChange.isPenContact(): Boolean = type == PointerType.Stylus || type == PointerType.Eraser

private fun PointerInputChange.isPressedPen(): Boolean = pressed && isPenContact()

private fun PointerInputChange.isPressedFinger(): Boolean = pressed && type == PointerType.Touch

/** Do not hand navigation back to a resting finger when the pen lifts. */
private suspend fun AwaitPointerEventScope.ignoreHand(first: List<PointerInputChange>) {
    var changes = first
    while (true) {
        changes.forEach { if (it.type == PointerType.Touch) it.consume() }
        if (changes.none { it.pressed }) return
        changes = awaitPointerEvent(PointerEventPass.Initial).changes
    }
}

private fun pinchStep(
    previous: List<PointerInputChange>,
    fingers: List<PointerInputChange>,
    controller: DrawBoxController,
    fling: PanFling,
) {
    val midpoint = (fingers[0].position + fingers[1].position) / 2f
    val span = (fingers[0].position - fingers[1].position).getDistance()
    val distance = if (!previous.isSamePair(fingers)) 0f else (previous[0].position - previous[1].position).getDistance()
    if (distance == 0f || span == 0f) return fling.begin(fingers[0].uptimeMillis, midpoint)
    val center = (previous[0].position + previous[1].position) / 2f
    controller.zoomBy(span / distance, center)
    controller.panBy(midpoint - center)
    fling.track(fingers[0].uptimeMillis, midpoint)
}

private fun List<PointerInputChange>.isSamePair(fingers: List<PointerInputChange>): Boolean =
    size == 2 && this[0].id == fingers[0].id && this[1].id == fingers[1].id

private fun consumeNavigationFrame(changes: List<PointerInputChange>, released: Boolean, fling: PanFling) {
    changes.forEach { it.consume() }
    if (released) fling.release(changes.first().uptimeMillis)
}

/**
 * Pans with the finger that went [down] once it moves past the slop, until it lifts (and throws the
 * board on at its speed) or a second finger joins for DrawBox's pinch (no throw). A finger lifted
 * without panning was a tap: nothing is taken.
 */
private suspend fun AwaitPointerEventScope.panWithOneFinger(down: PointerInputChange, fling: PanFling, pan: (Offset) -> Unit) {
    val start = awaitPanStart(down) ?: return
    fling.begin(start.uptimeMillis, start.position)
    pan(start.position - down.position)
    start.consume()
    while (true) {
        val change = nextPanPointer(fling) ?: return
        pan(change.positionChange())
        fling.track(change.uptimeMillis, change.position)
        change.consume()
    }
}

private suspend fun AwaitPointerEventScope.awaitPanStart(down: PointerInputChange): PointerInputChange? {
    while (true) {
        val change = nextPanPointer(null) ?: return null
        if (movedPastSlop(change, down)) return change
    }
}

private suspend fun AwaitPointerEventScope.nextPanPointer(fling: PanFling?): PointerInputChange? {
    val changes = awaitPointerEvent(PointerEventPass.Initial).changes
    if (changes.any { it.isPenContact() }) return null
    val pressed = changes.filter { it.pressed }
    if (fling != null && pressed.isEmpty()) consumeNavigationFrame(changes, released = true, fling = fling)
    return pressed.singleOrNull()
}
