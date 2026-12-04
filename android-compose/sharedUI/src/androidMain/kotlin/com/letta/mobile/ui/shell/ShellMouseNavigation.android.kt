package com.letta.mobile.ui.shell

import androidx.compose.ui.input.pointer.PointerEvent

// Android turns a mouse's back button into the system Back, which the host's back handling already
// answers; reading it here as well would step back twice.
internal actual fun PointerEvent.mouseNavigationPress(): MouseNavigation? = null
