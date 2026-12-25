package ca.oculair.baken.data.context.estimate

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/** Only admission is shared across paths; a flight publishes one read to all its waiters. */
internal class TranscriptReadFlights<T> {
    private val active = HashMap<String, CompletableFuture<T?>>()
    private val admission = Object()

    fun read(path: String, reused: (T) -> T, load: () -> T?): T? {
        val (result, owner) = acquire(path)
        if (!owner) return await(result)?.let(reused)
        try {
            return load().also { result.complete(it) }
        } catch (failure: Throwable) {
            result.completeExceptionally(failure)
            throw failure
        } finally {
            synchronized(admission) {
                active.remove(path)
                admission.notifyAll()
            }
        }
    }

    private fun acquire(path: String): Pair<CompletableFuture<T?>, Boolean> = synchronized(admission) {
        while (active.size >= 64 && path !in active) admission.wait()
        val existing = active[path]
        if (existing != null) existing to false
        else CompletableFuture<T?>().also { active[path] = it } to true
    }

    private fun await(result: CompletableFuture<T?>): T? = try {
        result.get()
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    }
}
