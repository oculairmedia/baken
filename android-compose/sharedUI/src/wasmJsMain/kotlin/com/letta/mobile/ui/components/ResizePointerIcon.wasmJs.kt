package com.letta.mobile.ui.components

import androidx.compose.ui.input.pointer.PointerIcon

// Compose for web exposes no public constructor for CSS cursors, so web keeps the default arrow
// over resize, move and grab handles (the documented fallback for platforms without one).

actual fun horizontalResizePointerIcon(): PointerIcon = PointerIcon.Default

actual fun resizePointerIcon(direction: ResizeDirection): PointerIcon = PointerIcon.Default

actual fun movePointerIcon(): PointerIcon = PointerIcon.Default

actual fun grabPointerIcon(): PointerIcon = PointerIcon.Default

actual fun grabbingPointerIcon(): PointerIcon = PointerIcon.Default

actual fun notAllowedPointerIcon(): PointerIcon = PointerIcon.Default
