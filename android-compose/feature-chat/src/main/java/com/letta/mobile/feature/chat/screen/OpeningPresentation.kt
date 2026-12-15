package com.letta.mobile.feature.chat.screen

/**
 * Returns the existing bound presentation only when it belongs to the same conversation. The
 * caller keeps it visible while a fresh lease opens, then atomically publishes that lease.
 */
internal fun openingPresentation(
    current: ChatPagingPresentation?,
    conversationId: String,
): ChatPagingPresentation? = current?.takeIf { it.conversationId == conversationId && it.hasBoundRoute }
