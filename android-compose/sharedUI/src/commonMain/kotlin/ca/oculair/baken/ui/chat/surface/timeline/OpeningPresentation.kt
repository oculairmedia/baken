package ca.oculair.baken.ui.chat.surface.timeline

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext

/** Retains visible content during reopening only when the bound conversation identity matches. */
internal fun <T> retainOpeningPresentation(current: T?, boundConversation: String?, openingConversation: String): T? =
    current?.takeIf { boundConversation != null && boundConversation == openingConversation }

/** Releases the previous viewport collector even when the replacement itself is cancelled. */
internal suspend fun releaseOpeningPresentation(job: Job?) = withContext(NonCancellable) { job?.cancelAndJoin() }

/** Cancels obsolete opening work without retiring the collector still supplying visible content. */
internal fun cancelSupersededOpening(previous: Job?, visible: Job?) {
    previous?.takeUnless { it === visible }?.cancel()
}
