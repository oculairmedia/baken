package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.AdminRpcResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject

/** Only identical, outstanding reads on one connection share a reply. No completed response is cached. */
internal class ChannelReads {
    private data class Read(val method: String, val params: JsonObject)
    private val pending = MutableStateFlow(emptyMap<Read, CompletableDeferred<AdminRpcResponse>>())

    suspend fun request(method: String, params: JsonObject, send: suspend () -> AdminRpcResponse): AdminRpcResponse {
        if (method !in READS) return send()
        val key = Read(method, params)
        while (true) {
            currentCoroutineContext().ensureActive()
            val reply = CompletableDeferred<AdminRpcResponse>()
            val existing = claim(key, reply) ?: return publish(key, reply, send)
            awaitReply(existing)?.let { return it }
        }
    }

    private fun claim(key: Read, reply: CompletableDeferred<AdminRpcResponse>): CompletableDeferred<AdminRpcResponse>? {
        while (true) {
            val snapshot = pending.value
            snapshot[key]?.let { return it }
            if (pending.compareAndSet(snapshot, snapshot + (key to reply))) return null
        }
    }

    private suspend fun awaitReply(reply: CompletableDeferred<AdminRpcResponse>): AdminRpcResponse? = try {
        reply.await()
    } catch (_: CancellationException) {
        // Only retry if the sender, not this waiter, departed.
        currentCoroutineContext().ensureActive()
        null
    }

    private suspend fun publish(
        key: Read,
        reply: CompletableDeferred<AdminRpcResponse>,
        send: suspend () -> AdminRpcResponse,
    ): AdminRpcResponse {
        val result = try {
            runCatching { send() }
        } finally {
            pending.update { it - key }
        }
        result.fold(reply::complete, reply::completeExceptionally)
        return result.getOrThrow()
    }

    private companion object {
        val READS = setOf("agent.list", "conversation.list", "conversation.get", "model.list", "agent.context")
    }
}
