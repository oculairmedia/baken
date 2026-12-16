package com.letta.mobile.data.teleport

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject

/**
 * One coordinator per node. The waiter belongs to the peer. The operation belongs to the node,
 * so disconnecting the initiator neither reopens the writer nor abandons an admitted target.
 * A loopback changes the process, never the placement epoch.
 */
internal class LoopbackTeleportExecutor(
    private val nodeScope: CoroutineScope,
    private val host: LoopbackTeleportHost,
) : TeleportExecutor {
    private val running = MutableStateFlow<Map<String, Attempt>>(emptyMap())

    private inner class Attempt(request: TeleportRequest) {
        val key = request.key
        private val canContinue = MutableStateFlow(true)
        private val operation = nodeScope.async(start = CoroutineStart.LAZY) {
            // One failed attempt does not cancel unrelated operations in the node scope.
            runCatching { runOnce(request, this@Attempt) }.onFailure {
                if (it is CancellationException || it !is Exception) throw it
            }
        }

        fun start() {
            operation.invokeOnCompletion {
                running.update { if (it[key.agentId] === this) it - key.agentId else it }
            }
            operation.start()
        }

        fun discard() = operation.cancel()
        suspend fun await(): TeleportReady = operation.await().getOrThrow()

        fun requestAbort() {
            canContinue.value = false
        }

        // Once the target can have accepted the input, only a definite refusal permits resumption.
        fun beforeTargetArm(): Boolean = canContinue.value
        fun beginAdmission(): Boolean = canContinue.compareAndSet(expect = true, update = false)
    }

    override fun activeConversations(scope: TeleportRuntimeScope) = host.activeConversations(scope)

    override suspend fun guaranteesFor(scope: TeleportRuntimeScope): TeleportGuarantees? =
        if (host.available(scope)) TeleportGuarantees(true, true, true) else null

    override suspend fun outcomeOf(key: TeleportKey): TeleportReady? {
        attempt(key)?.let { return it.await() }
        return verifiedReplay(key) ?: attempt(key)?.await()
    }

    override suspend fun teleport(request: TeleportRequest): TeleportReady {
        val key = request.key
        while (true) {
            val snapshot = running.value
            val other = snapshot[key.agentId]
            if (other != null) {
                if (other.key == key) return other.await()
                return verifiedReplay(key) ?: request.refuse("Another handoff is in progress for this agent")
            }
            val candidate = Attempt(request)
            if (running.compareAndSet(snapshot, snapshot + (key.agentId to candidate))) {
                candidate.start()
                return candidate.await()
            }
            candidate.discard()
        }
    }

    override suspend fun fail(failed: TeleportFailed): TeleportFailedAck? {
        attempt(failed.key)?.let { operation ->
            operation.requestAbort()
            operation.await()
        }
        // Only a durable abort is acknowledged. A refused preflight and an unknown key are silent.
        val outcome = verifiedReplay(failed.key) ?: return null
        val id = failed.requestId ?: return null
        return if (outcome.success) null else TeleportFailedAck(id, failed.teleportId, failed.runtime)
    }

    private fun attempt(key: TeleportKey) = running.value[key.agentId]?.takeIf { it.key == key }

    // A mismatched record is corrupt, never an invitation to start another handoff.
    private suspend fun verifiedReplay(key: TeleportKey): TeleportReady? {
        val ready = host.replay(key) ?: return null
        val recorded = TeleportKey(ready.runtime.agentId, ready.runtime.conversationId, ready.teleportId)
        check(recorded == key) { "Teleport outcome key mismatch" }
        return ready
    }

    private suspend fun runOnce(request: TeleportRequest, attempt: Attempt): TeleportReady {
        // The first lookup may have raced a previous flight settling and leaving the map.
        verifiedReplay(request.key)?.let { return it }
        val local = host.identity
        if (request.target.deviceId != local.deviceId) return request.refuse(TeleportResponder.UNSUPPORTED)
        val reservation = host.reserve(request) ?: return verifiedReplay(request.key)
            ?: request.refuse(TeleportResponder.UNSUPPORTED)
        var settled = false
        try {
            val answer = reservation.transfer(request, local, attempt)
            settled = true
            return answer
        } finally {
            // Lost target ACKs, cancellation and failed durable writes are all uncertain.
            if (!settled) reservation.fence()
        }
    }

    private suspend fun LoopbackReservation.transfer(
        request: TeleportRequest,
        local: TeleportSource,
        attempt: Attempt,
    ): TeleportReady {
        if (!distinctProcesses()) {
            releaseUnstarted()
            return request.refuse(TeleportResponder.UNSUPPORTED)
        }
        arm()
        val ready = source.runtime.request(request)
        if (!ready.success) {
            abort(ready)
            return ready
        }
        if (!attempt.beforeTargetArm()) return resumeSource(request, "teleport_failed")
        var reason = "continuation_refused"
        val payload = target.runtime.continueOnTarget(request, ready, local) {
            attempt.beginAdmission().also { allowed -> if (!allowed) reason = "teleport_failed" }
        }
        return if (payload == null) {
            resumeSource(request, reason)
        } else {
            promote(ready, payload)
            ready
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun LoopbackReservation.resumeSource(request: TeleportRequest, reason: String): TeleportReady {
        val failed = TeleportFailed(Uuid.random().toString(), request.teleportId, request.runtime, reason)
        checkNotNull(source.runtime.fail(failed))
        val answer = request.refuse(reason)
        abort(answer)
        return answer
    }
}

private fun LoopbackReservation.distinctProcesses(): Boolean =
    source.processId > 0 && target.processId > 0 && source.processId != target.processId && source.runtime !== target.runtime

private fun TeleportRequest.refuse(reason: String) = TeleportReady(
    JsonObject(emptyMap()), teleportId, runtime, success = false, activeTurn = false, error = reason,
)
