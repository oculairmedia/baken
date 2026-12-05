package com.letta.mobile.ui.input

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput

/*
 * A finger's mouse echo. The desktop host sends all of a window's contacts in one event, each typed
 * by its device, and on Windows a finger can arrive with a mouse-typed contact beside it: the
 * pointer Windows emulates for the finger. It is a second pressed pointer that trails the finger
 * or sits off it (a maximized or full-screen window shifts and scales the two differently). Read
 * as a pointer of its own it turned a one-finger scroll into a pinch-zoom, and a mouse press on a
 * row under it took over the drag.
 */

/** A mouse-typed change in an event that also carries a finger. */
private fun PointerInputChange.isTouchEchoIn(event: PointerEvent): Boolean =
    type == PointerType.Mouse && event.changes.any { it.type == PointerType.Touch }

/**
 * Consumes a finger's mouse echo before anything under this node sees it, so mouse handlers (text
 * selection, hover, mouse drags) leave the finger's gesture alone. Goes on a window's root.
 */
fun Modifier.consumeTouchEcho(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            event.changes.forEach { if (it.isTouchEchoIn(event)) it.consume() }
        }
    }
}

/**
 * This event without a finger's mouse echo. A consumed change still reads as pressed, so gestures
 * that count or measure pointers (pinch, pan, centroid) read this instead of the raw event: a
 * mouse is never one of a pinch's fingers.
 */
internal fun PointerEvent.withoutTouchEcho(): PointerEvent {
    if (changes.none { it.isTouchEchoIn(this) }) return this
    return PointerEvent(changes.filterNot { it.isTouchEchoIn(this) })
}
