package com.letta.mobile.data.pairing.join.machine

import com.letta.mobile.data.pairing.join.HostNonce
import com.letta.mobile.data.pairing.join.JoinChannel
import com.letta.mobile.data.pairing.join.JoinFrame
import com.letta.mobile.data.pairing.join.JoinListener
import com.letta.mobile.data.pairing.join.JoinNodeId
import com.letta.mobile.data.pairing.join.JoinNonce
import com.letta.mobile.data.pairing.join.JoinPolicy
import com.letta.mobile.data.pairing.join.JoinRandom
import com.letta.mobile.data.pairing.join.JoinRequest
import com.letta.mobile.data.pairing.join.JoinRequestCodec
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The browser's side of signing in by QR. [run] binds the browser's listener, shows a QR with a fresh nonce
 * (redrawn every [JoinPolicy.QR_TTL_SEC]), and waits for a host to dial in. A host's welcome shows the
 * comparison code; its admission hands that host to [onAdmitted] (which saves it as this browser's backend)
 * after the listener is closed, so the browser then dials the App Server as a normal paired device with the
 * same identity.
 *
 * [randomBytes] must be a cryptographic source (WebCrypto in the browser). The rules live in
 * [BrowserJoinMachine]; this class only moves frames and time.
 */
class BrowserJoin(
    private val listen: suspend () -> JoinListener,
    private val onAdmitted: suspend (host: JoinNodeId) -> Unit,
    private val displayName: String,
    private val randomBytes: (Int) -> ByteArray,
    private val nowSec: () -> Long,
) {
    private val _state = MutableStateFlow<BrowserJoinState?>(null)

    /** Null while the listener binds; then the QR, the code, and a final state. */
    val state: StateFlow<BrowserJoinState?> = _state.asStateFlow()

    private var conversation: JoinChannel? = null

    /** The QR's text while one is shown. */
    val link: String? get() = (_state.value as? BrowserJoinState.ShowingCode)?.request?.let(JoinRequestCodec::encode)

    /** Runs one sign-in to its end: admitted, refused or expired. Call again to start over. */
    suspend fun run() {
        _state.value = null
        val listener = listen()
        var admittedBy: JoinNodeId? = null
        try {
            while (admittedBy == null && !isFinal()) {
                val shown = BrowserJoinState.ShowingCode(newRequest(listener.self))
                _state.value = shown
                val channel = withTimeoutOrNull(JoinPolicy.QR_TTL_SEC.seconds) { listener.accept() } ?: continue
                admittedBy = converse(channel)
            }
        } finally {
            listener.close()
        }
        // Only now, with the listener closed: the relay keeps one connection per NodeId.
        admittedBy?.let { host -> onAdmitted(host) }
    }

    /** The person says the code here differs from the approver's: tell the host no and stop. */
    suspend fun codesDiffer() {
        if (_state.value !is BrowserJoinState.Waiting) return
        _state.update { current -> current?.let { BrowserJoinMachine.next(it, BrowserJoinEvent.CodeMismatch) } }
        conversation?.let { channel ->
            runCatching { channel.send(JoinFrame.encode(JoinFrame.Mismatch)) }
            channel.close()
        }
    }

    /**
     * Reads one host's frames until the sign-in ends or the host hangs up. Answers the admitting host, or
     * null to go back to showing the QR (a stale or foreign welcome, or a host that left before welcoming).
     */
    private suspend fun converse(channel: JoinChannel): JoinNodeId? {
        conversation = channel
        val request = checkNotNull(_state.value).request
        val remainingSec = JoinPolicy.browserDeadlineSec(request) - nowSec()
        withTimeoutOrNull(remainingSec.coerceAtLeast(0).seconds) {
            while (!isFinal()) {
                val text = channel.receive() ?: break
                val event = eventOf(channel.remote, text)
                if (event != null) _state.update { current -> current?.let { BrowserJoinMachine.next(it, event) } }
            }
        }
        conversation = null
        channel.close()
        return when (val state = _state.value) {
            is BrowserJoinState.Admitted -> state.host
            is BrowserJoinState.Waiting -> {
                // The host that showed this code is gone or out of time: this sign-in cannot finish.
                _state.value = BrowserJoinMachine.next(state, BrowserJoinEvent.Tick(JoinPolicy.browserDeadlineSec(request)))
                null
            }
            else -> null
        }
    }

    private fun eventOf(host: JoinNodeId, text: String): BrowserJoinEvent? = when (val frame = JoinFrame.decode(text)) {
        is JoinFrame.Welcome -> {
            val nonce = JoinNonce.parse(frame.nonce)
            val hostNonce = HostNonce.parse(frame.hostNonce)
            if (nonce == null || hostNonce == null) null else BrowserJoinEvent.Welcome(host, nonce, hostNonce)
        }
        JoinFrame.Admitted -> BrowserJoinEvent.AdmittedBy(host)
        JoinFrame.Refused -> BrowserJoinEvent.RefusedBy(host)
        else -> null
    }

    private fun isFinal(): Boolean = when (_state.value) {
        is BrowserJoinState.Admitted, is BrowserJoinState.Refused, is BrowserJoinState.Expired -> true
        else -> false
    }

    private fun newRequest(self: JoinNodeId): JoinRequest =
        JoinRequest(self, displayName, checkNotNull(JoinNonce.of(randomBytes(JoinRandom.BYTES))), nowSec())
}
