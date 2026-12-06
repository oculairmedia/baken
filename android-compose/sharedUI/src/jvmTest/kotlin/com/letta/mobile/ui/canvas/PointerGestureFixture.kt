package com.letta.mobile.ui.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.PointerType

// Compose only exposes the changes-only constructor publicly on JVM.
@Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
internal fun gestureEvent(
    type: PointerEventType,
    position: Offset = Offset(40f, 60f),
    scroll: Offset = Offset.Zero,
    pan: Offset = Offset.Zero,
    scale: Float = 1f,
    modifiers: PointerKeyboardModifiers = PointerKeyboardModifiers(),
): PointerEvent {
    val change = PointerInputChange(
        id = PointerId(0),
        uptimeMillis = 20L,
        position = position,
        pressed = false,
        pressure = 1f,
        previousUptimeMillis = 10L,
        previousPosition = position,
        previousPressed = false,
        isInitiallyConsumed = false,
        type = PointerType.Mouse,
        scrollDelta = scroll,
        scaleFactor = scale,
        panOffset = pan,
    )
    return PointerEvent(
        changes = listOf(change),
        buttons = PointerButtons(),
        keyboardModifiers = modifiers,
        type = type,
        nativeEvent = null,
        button = null,
    )
}
