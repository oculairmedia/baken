package ca.oculair.baken.data.node.attach

import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeLinkClosure
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.AdminRpcResponse
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** One authenticated dial only. No completed result, even a denial, is reused by a later refresh. */
internal class SessionReads(private val scope: CoroutineScope) {
    private val lock = Mutex()
    private val reads = mutableMapOf<Pair<String, JsonObject>, Read>()

    suspend fun call(method: String, params: JsonObject, send: suspend () -> AdminRpcResponse): AdminRpcResponse {
        if (method !in SHARED_READS) {
            // An unknown call could be a write. A subsequent refresh must not join a pre-write read.
            return try {
                send()
            } finally {
                withContext(NonCancellable) { lock.withLock { reads.clear() } }
            }
        }
        val key = method to params
        val read = lock.withLock {
            val current = reads[key]?.takeUnless { it.answer.isCompleted }
            val active = current ?: Read(scope.async(start = CoroutineStart.LAZY) { runCatchingCancellable { send() } })
            reads[key] = active
            active.waiters++
            active
        }
        return try {
            read.answer.await().getOrThrow()
        } catch (cancelled: CancellationException) {
            // Dial teardown cancels the shared child, not the independent caller waiting to retry.
            currentCoroutineContext().ensureActive()
            throw NodeCarrierException(NodeCarrierFailure.Closed(NodeLinkClosure.LOST))
        } finally {
            withContext(NonCancellable) { release(key, read) }
        }
    }

    private suspend fun release(key: Pair<String, JsonObject>, read: Read) {
        lock.withLock {
            read.waiters--
            if (read.waiters == 0) {
                if (reads[key] === read) reads.remove(key)
                read.answer.cancel()
            }
        }
    }

    private class Read(val answer: Deferred<Result<AdminRpcResponse>>) {
        var waiters = 0
    }

    private companion object {
        // Never collapse writes, health checks or reads that register a viewer on the host.
        val SHARED_READS = setOf(
            "agent.list", "agent.count", "plugins.list", "tool.list", "mailbox.list", "permission_mode.get", "voice.setup.get",
        )
    }
}
