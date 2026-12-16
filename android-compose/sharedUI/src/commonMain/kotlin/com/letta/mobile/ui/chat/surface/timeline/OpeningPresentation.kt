package com.letta.mobile.ui.chat.surface.timeline

/** Retains visible content during reopening only when the bound conversation identity matches. */
fun <T> retainOpeningPresentation(current: T?, boundConversation: String?, openingConversation: String): T? =
    current?.takeIf { boundConversation != null && boundConversation == openingConversation }
