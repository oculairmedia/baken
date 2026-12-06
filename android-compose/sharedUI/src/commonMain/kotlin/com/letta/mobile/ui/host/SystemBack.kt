package com.letta.mobile.ui.host

import androidx.compose.runtime.Composable

/**
 * The system Back while [enabled] calls [onBack] instead of leaving: it folds the canvas bubble's card
 * (the recents first, then the card) as Back closes an expanded Android bubble, and steps back out of
 * a sub-page or an open search. Android binds the activity's back dispatcher; desktop and web have no
 * system Back.
 */
@Composable
internal expect fun SystemBackHandler(enabled: Boolean, onBack: () -> Unit)
