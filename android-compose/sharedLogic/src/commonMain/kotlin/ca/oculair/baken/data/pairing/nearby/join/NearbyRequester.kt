package ca.oculair.baken.data.pairing.nearby.join

import ca.oculair.baken.data.pairing.join.ComparisonCode
import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.JoinNonce
import ca.oculair.baken.data.pairing.join.JoinPolicy
import ca.oculair.baken.data.pairing.join.JoinRandom
import ca.oculair.baken.data.pairing.join.JoinRequest
import ca.oculair.baken.data.pairing.join.NearbyJoinWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** What the host says it gave this device on admission: the [access] role and the [agentIds] (null: every agent). */
data class AdmittedGrant(val access: JoinAccess?, val agentIds: Set<String>?)

private fun JoinFrame.Admitted.grant(): AdmittedGrant? =
    if (access == null && agentIds == null) null else AdmittedGrant(JoinAccess.of(access), agentIds?.toSet())

fun interface NearbyRequesterDialer {
    suspend fun dial(host: JoinNodeId): JoinChannel
}

sealed interface NearbyRequesterState {
    data object Idle : NearbyRequesterState
    data class Requesting(val host: JoinNodeId) : NearbyRequesterState
    data class WaitingForApproval(val host: JoinNodeId) : NearbyRequesterState
    data class Comparing(val host: JoinNodeId, val code: ComparisonCode) : NearbyRequesterState
    /** Let in by [host]; [grant] is what it says it gave this device, null when it does not say (an older host). */
    data class Admitted(val host: JoinNodeId, val grant: AdmittedGrant? = null) : NearbyRequesterState
    data class Refused(val host: JoinNodeId) : NearbyRequesterState
    data class Failed(val host: JoinNodeId, val reason: Failure) : NearbyRequesterState
    data class Cancelled(val host: JoinNodeId) : NearbyRequesterState

    enum class Failure { DIAL, IDENTITY, ACK, PROTOCOL, EXPIRED, SAVE }
}

class NearbyRequester(
    private val dialer: NearbyRequesterDialer,
    private val saveHost: suspend (JoinNodeId) -> Unit,
    private val self: suspend () -> JoinNodeId,
    private val displayName: String,
    private val randomBytes: (Int) -> ByteArray,
    private val nowSec: () -> Long,
) {
    private val _state = MutableStateFlow<NearbyRequesterState>(NearbyRequesterState.Idle)
    val state: StateFlow<NearbyRequesterState> = _state.asStateFlow()

    private val lifecycle = Mutex()
    private var channel: JoinChannel? = null
    private var generation = 0L
    private var confirmation = CompletableDeferred<Boolean>()

    /** Discovery is unauthenticated: even an admitted response must not silently activate a stranger's host. */
    fun confirmCode(code: ComparisonCode) {
        val pending = confirmation
        if ((_state.value as? NearbyRequesterState.Comparing)?.code == code) pending.complete(true)
    }

    suspend fun request(host: JoinNodeId, access: JoinAccess) {
        val attempt = begin(host)
        val request = createRequest(attempt, host, access)
        val encoded = request?.let(NearbyJoinWire::encodeRequest)
        if (request != null && encoded != null) converse(attempt, host, request, encoded)
        if (request != null && encoded == null) publish(attempt, failed(host, NearbyRequesterState.Failure.PROTOCOL))
    }

    suspend fun cancel() {
        val active = lifecycle.withLock {
            val host = hostOf(_state.value)
            if (host == null || !isRunning(_state.value)) return
            confirmation.complete(false)
            ++generation
            _state.value = NearbyRequesterState.Cancelled(host)
            channel.also { channel = null }
        }
        withContext(NonCancellable) { runCatching { active?.close() } }
    }

    private suspend fun begin(host: JoinNodeId): Long = lifecycle.withLock {
        check(!isRunning(_state.value)) { "nearby join already running" }
        confirmation = CompletableDeferred()
        (++generation).also { _state.value = NearbyRequesterState.Requesting(host) }
    }

    private suspend fun createRequest(attempt: Long, host: JoinNodeId, access: JoinAccess): NearbyJoinWire.Request? = try {
        val createdAt = nowSec()
        NearbyJoinWire.Request(
            requestId = requestId(),
            requester = self(),
            displayName = displayName,
            host = host,
            nonce = checkNotNull(JoinNonce.of(randomBytes(JoinRandom.BYTES))),
            createdAtSec = createdAt,
            expiresAtSec = createdAt + JoinPolicy.PENDING_TTL_SEC,
            requestedAccess = access,
        )
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        publish(attempt, failed(host, NearbyRequesterState.Failure.IDENTITY))
        null
    }

    private suspend fun converse(
        attempt: Long,
        host: JoinNodeId,
        request: NearbyJoinWire.Request,
        encoded: String,
    ) {
        var conversation: JoinChannel? = null
        try {
            conversation = dialer.dial(host)
            if (attach(attempt, conversation)) exchange(attempt, conversation, request, encoded)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            publish(attempt, failed(host, NearbyRequesterState.Failure.DIAL))
        } finally {
            detach(attempt, conversation)
            withContext(NonCancellable) { runCatching { conversation?.close() } }
        }
    }

    private suspend fun exchange(
        attempt: Long,
        conversation: JoinChannel,
        request: NearbyJoinWire.Request,
        encoded: String,
    ) {
        if (conversation.remote != request.host) {
            publish(attempt, failed(request.host, NearbyRequesterState.Failure.IDENTITY))
        } else {
            conversation.send(encoded)
            val ack = withTimeoutOrNull(REQUEST_TIMEOUT) { conversation.receive() }
            if (NearbyJoinWire.decodeAcknowledgement(ack ?: "") == NearbyJoinWire.Acknowledgement(request.requestId)) {
                publish(attempt, NearbyRequesterState.WaitingForApproval(request.host))
                FrameReader().awaitFrames(attempt, conversation, request)
            } else {
                publish(attempt, failed(request.host, NearbyRequesterState.Failure.ACK))
            }
        }
    }

    private inner class FrameReader {
        suspend fun awaitFrames(attempt: Long, conversation: JoinChannel, request: NearbyJoinWire.Request) {
            var phase = FramePhase.AWAITING_WELCOME
            while (phase.running && isCurrent(attempt)) {
                phase = receiveFrame(attempt, conversation, request, phase)
            }
        }

        private suspend fun receiveFrame(
            attempt: Long,
            conversation: JoinChannel,
            request: NearbyJoinWire.Request,
            phase: FramePhase,
        ): FramePhase {
            val remaining = (request.expiresAtSec - nowSec()).coerceAtLeast(0)
            val raw = if (remaining == 0L) null else withTimeoutOrNull(remaining.seconds) { conversation.receive() }
            return if (raw == null) {
                publish(attempt, failed(request.host, NearbyRequesterState.Failure.EXPIRED))
                FramePhase.DONE
            } else {
                handleFrame(attempt, request, phase, JoinFrame.decode(raw))
            }
        }

        private suspend fun handleFrame(
            attempt: Long,
            request: NearbyJoinWire.Request,
            phase: FramePhase,
            frame: JoinFrame?,
        ): FramePhase = when {
            phase == FramePhase.AWAITING_WELCOME && frame is JoinFrame.Welcome -> welcome(attempt, request, frame)
            phase == FramePhase.COMPARING && frame is JoinFrame.Admitted -> admitted(attempt, request, frame)
            phase == FramePhase.COMPARING && frame == JoinFrame.Refused -> refused(attempt, request.host)
            else -> protocolFailure(attempt, request.host)
        }

        private suspend fun welcome(
            attempt: Long,
            request: NearbyJoinWire.Request,
            frame: JoinFrame.Welcome,
        ): FramePhase {
            val hostNonce = HostNonce.parse(frame.hostNonce)
            if (JoinNonce.parse(frame.nonce) != request.nonce || hostNonce == null) {
                return protocolFailure(attempt, request.host)
            }
            val joinRequest = JoinRequest(request.requester, request.displayName, request.nonce, request.createdAtSec)
            publish(attempt, NearbyRequesterState.Comparing(request.host, ComparisonCode.of(request.host, joinRequest, hostNonce)))
            return FramePhase.COMPARING
        }

        private suspend fun admitted(attempt: Long, request: NearbyJoinWire.Request, frame: JoinFrame.Admitted): FramePhase {
            val pending = lifecycle.withLock { confirmation.takeIf { generation == attempt } } ?: return FramePhase.DONE
            val remaining = (request.expiresAtSec - nowSec()).coerceAtLeast(0)
            if (withTimeoutOrNull(remaining.seconds) { pending.await() } == true) {
                saveAdmitted(attempt, request.host, frame)
            } else {
                publish(attempt, failed(request.host, NearbyRequesterState.Failure.EXPIRED))
            }
            return FramePhase.DONE
        }

        private suspend fun refused(attempt: Long, host: JoinNodeId): FramePhase {
            publish(attempt, NearbyRequesterState.Refused(host))
            return FramePhase.DONE
        }

        private suspend fun protocolFailure(attempt: Long, host: JoinNodeId): FramePhase {
            publish(attempt, failed(host, NearbyRequesterState.Failure.PROTOCOL))
            return FramePhase.DONE
        }
    }

    private suspend fun saveAdmitted(attempt: Long, host: JoinNodeId, frame: JoinFrame.Admitted) {
        if (!isCurrent(attempt)) return
        try {
            lifecycle.withLock {
                if (generation != attempt) return
                saveHost(host)
                if (generation == attempt) _state.value = NearbyRequesterState.Admitted(host, frame.grant())
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            publish(attempt, failed(host, NearbyRequesterState.Failure.SAVE))
        }
    }

    private suspend fun attach(attempt: Long, conversation: JoinChannel): Boolean = lifecycle.withLock {
        (generation == attempt).also { current -> if (current) channel = conversation }
    }

    private suspend fun detach(attempt: Long, conversation: JoinChannel?) = lifecycle.withLock {
        if (generation == attempt && channel === conversation) channel = null
    }

    private suspend fun isCurrent(attempt: Long): Boolean = lifecycle.withLock { generation == attempt }

    private suspend fun publish(attempt: Long, next: NearbyRequesterState): Boolean = lifecycle.withLock {
        (generation == attempt).also { current -> if (current) _state.value = next }
    }

    private fun requestId(): String = randomBytes(REQUEST_ID_BYTES).joinToString("") { byte ->
        byte.toUByte().toString(16).padStart(2, '0')
    }

    private enum class FramePhase(val running: Boolean) {
        AWAITING_WELCOME(true),
        COMPARING(true),
        DONE(false),
    }

    private companion object {
        val REQUEST_TIMEOUT = 10.seconds
        const val REQUEST_ID_BYTES = 16
    }
}

private fun failed(host: JoinNodeId, reason: NearbyRequesterState.Failure) = NearbyRequesterState.Failed(host, reason)

private fun isRunning(state: NearbyRequesterState): Boolean = state is NearbyRequesterState.Requesting ||
    state is NearbyRequesterState.WaitingForApproval || state is NearbyRequesterState.Comparing

private fun hostOf(state: NearbyRequesterState): JoinNodeId? = when (state) {
    is NearbyRequesterState.Requesting -> state.host
    is NearbyRequesterState.WaitingForApproval -> state.host
    is NearbyRequesterState.Comparing -> state.host
    else -> null
}
