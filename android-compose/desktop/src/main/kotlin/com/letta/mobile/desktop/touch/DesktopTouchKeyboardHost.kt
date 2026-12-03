package com.letta.mobile.desktop.touch

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor

/**
 * Raises the Windows touch keyboard for a Compose text-input session when, and only when, a finger
 * started it. Compose suspends inside the interceptor for the session's lifetime, so `finally` is
 * the moment the field loses focus.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DesktopTouchKeyboardHost(
    controller: DesktopTouchKeyboardController = DesktopWindowsTouchKeyboard,
    origin: DesktopTouchOriginTracker = DesktopTouchOrigin,
    content: @Composable () -> Unit,
) {
    val gate = remember(controller, origin) { DesktopTouchKeyboardSessionGate(controller, origin) }
    DisposableEffect(gate) {
        DesktopTouchKeyboardTaps.gate = gate
        onDispose { if (DesktopTouchKeyboardTaps.gate === gate) DesktopTouchKeyboardTaps.gate = null }
    }
    val interceptor = remember(gate) {
        PlatformTextInputInterceptor { request, nextHandler ->
            val raised = gate.begin()
            try { nextHandler.startInputMethod(request) } finally { gate.end(raised) }
        }
    }
    InterceptPlatformTextInput(interceptor = interceptor, content = content)
}

/** Records every press, and whether a finger or pen made it, before any child sees it. */
internal fun Modifier.recordTouchOrigin(origin: DesktopTouchOriginTracker = DesktopTouchOrigin): Modifier = pointerInput(origin) {
    awaitPointerEventScope {
        while (true) {
            val press = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.pressed && !it.previousPressed } ?: continue
            val touch = press.type == PointerType.Touch || press.type == PointerType.Stylus
            origin.record(isTouch = touch, atMillis = System.currentTimeMillis())
            if (press.type == PointerType.Touch) DesktopTouchKeyboardTaps.gate?.fingerTapped()
        }
    }
}
