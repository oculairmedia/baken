package ca.oculair.baken.data.timeline

import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.awaitCancellation

/**
 * Owns one timeline viewport in the caller's job. [open] can finish after selection changes;
 * even that presentation must be closed, but only the current selection can publish or fail.
 * Returns the current failure for host-specific rendering, or null for a superseded opening.
 * A published viewport lives until cancellation, which always propagates to the caller.
 */
suspend fun <T> holdTimelinePresentation(
    open: suspend () -> T,
    isCurrent: () -> Boolean,
    publish: suspend (T) -> Unit,
    close: suspend (T) -> Unit,
): Exception? = runCatchingCancellable {
    val presentation = open()
    try {
        if (isCurrent()) {
            publish(presentation)
            awaitCancellation()
        }
    } finally {
        close(presentation)
    }
}.exceptionOrNull()?.let { failure ->
    if (failure !is Exception) throw failure
    failure.takeIf { isCurrent() }
}
