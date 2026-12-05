package com.letta.mobile.ui.shell

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType

// Desktop and web report which button a press was for.
@OptIn(ExperimentalComposeUiApi::class)
internal actual fun PointerEvent.mouseNavigationPress(): MouseNavigation? {
    if (type != PointerEventType.Press) return null
    return when (button) {
        PointerButton.Back -> MouseNavigation.Back
        PointerButton.Forward -> MouseNavigation.Forward
        else -> null
    }
}
