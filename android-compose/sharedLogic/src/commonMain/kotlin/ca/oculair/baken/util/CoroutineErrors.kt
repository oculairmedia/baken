package ca.oculair.baken.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Like [runCatching], but rethrows [CancellationException] so structured
 * cancellation is not turned into `Result.failure`.
 *
 * Prefer this whenever [block] suspends (or calls into code that may).
 */
suspend inline fun <T> runCatchingCancellable(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }

/**
 * Waits for work another caller is running and shares through this [Deferred]. Null when that work
 * was cancelled, usually with the caller running it, while this caller still wants the answer: it
 * should then run the work itself. This caller's own cancellation is thrown as usual.
 */
internal suspend fun <T : Any> Deferred<T>.awaitUnlessAbandoned(): T? = try {
    await()
} catch (cancelled: CancellationException) {
    currentCoroutineContext().ensureActive()
    if (!isCancelled) throw cancelled
    null
}

/** Typed indication for callers that should reconcile an interrupted operation. */
internal interface LinkFailure {
    val lostLink: Boolean
}
