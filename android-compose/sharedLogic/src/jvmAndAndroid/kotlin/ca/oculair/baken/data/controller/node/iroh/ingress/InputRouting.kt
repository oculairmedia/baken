package ca.oculair.baken.data.controller.node.iroh.ingress

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** What happens to routed input jobs. The connection logs it, so this package needs no telemetry import. */
internal interface InputRoutingEvents {
    fun started(activeJobs: Int)
    fun routeFailed(error: Exception)
    fun finished(cause: Throwable?)
    fun draining(activeJobs: Int)
    fun drainTimedOut(activeJobs: Int)
}

internal class InputRouting<K, T>(private val events: InputRoutingEvents) {
    private val tails = ConcurrentHashMap<K, CompletableDeferred<Unit>>()
    private val routingJobs = ConcurrentHashMap<Job, CompletableDeferred<Unit>>()
    private val active = LinkedHashSet<Job>()
    private val mutex = Mutex()

    val pendingCount: Int get() = tails.size

    suspend fun CoroutineScope.start(
        routeKey: K,
        original: T?,
        finishAdmission: (InputRoute<T>) -> Unit,
        body: suspend (InputRoute<T>) -> Unit,
    ) {
        val routed = CompletableDeferred<Unit>()
        val previous = tails.put(routeKey, routed)
        val route = InputRoute(original, AtomicBoolean(false), AtomicBoolean(false), routed)
        val job = launch(start = CoroutineStart.LAZY) {
            previous?.await()
            runRoute(route, body)
        }
        routingJobs[job] = routed
        job.invokeOnCompletion { cause ->
            finishAdmission(route)
            tails.remove(routeKey, routed)
            routingJobs.remove(job)
            routed.complete(Unit)
            launch { recordCompletion(job, cause) }
        }
        mutex.withLock { active += job }
        events.started(active.size)
        job.start()
    }

    @Suppress("TooGenericExceptionCaught") // A single route failure must not cancel the control reader.
    private suspend fun runRoute(route: InputRoute<T>, body: suspend (InputRoute<T>) -> Unit) {
        try {
            body(route)
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Exception) {
            events.routeFailed(error)
        }
    }

    private suspend fun recordCompletion(job: Job, cause: Throwable?) {
        mutex.withLock { active.remove(job) }
        events.finished(cause)
    }

    suspend fun close(timeout: Duration) {
        routingJobs.forEach { (job, routed) ->
            if (!routed.isCompleted) job.cancel()
        }
        val jobs = mutex.withLock { active.toList() }
        if (jobs.isEmpty()) return
        events.draining(jobs.size)
        val completed = withTimeoutOrNull(timeout) {
            jobs.joinAll()
            true
        } ?: false
        if (completed) return
        events.drainTimedOut(jobs.count { it.isActive })
        jobs.forEach { job ->
            job.cancel(CancellationException("control channel closed before stream job completed"))
        }
        jobs.joinAll()
    }
}
