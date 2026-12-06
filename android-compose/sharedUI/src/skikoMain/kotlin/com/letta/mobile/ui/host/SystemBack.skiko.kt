package com.letta.mobile.ui.host

import androidx.compose.runtime.Composable

/** No system Back on desktop or web: each surface's own close or collapse control does it. */
@Composable
internal actual fun SystemBackHandler(enabled: Boolean, onBack: () -> Unit) = Unit
