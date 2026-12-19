package ca.oculair.baken.data.pairing.join.machine

import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.JoinListener
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.JoinNonce
import ca.oculair.baken.data.pairing.join.JoinPolicy
import ca.oculair.baken.data.pairing.join.JoinRandom
import ca.oculair.baken.data.pairing.join.JoinRequest
import ca.oculair.baken.data.pairing.join.JoinRequestCodec
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The browser's side of signing in by QR. [run] binds the browser's listener, shows a QR with a fresh nonce
 * (redrawn every [JoinPolicy.QR_TTL_SEC]), and waits for a host to dial in. A host's welcome shows the
 * comparison code. A bound listener verifies and commits the admitted host after closing. Standalone
 * protocol clients receive [onAdmitted] instead. Only a completed handoff is shown as admitted.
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

    private val running = Mutex()
    private var conversation: JoinChannel? = null

    /** The QR's text while one is shown. */
    val link: String? get() = (_state.value as? BrowserJoinState.ShowingCode)?.request?.let(JoinRequestCodec::encode)

    /** Runs one sign-in to its end. Retrying after cancellation waits for the previous listener to close. */
    suspend fun run() {
        running.withLock {
            _state.value = null
            val listener = listen()
            val owner = listener as? BrowserAdmissionListener
            try {
                val admitted = exchange(listener, owner) ?: return
                // The relay keeps one connection per NodeId. Save only after closing the listener.
                currentCoroutineContext().ensureActive()
                if (owner != null) owner.commit(admitted) else onAdmitted(admitted.host)
                _state.value = admitted
            } finally {
                owner?.abandon()
            }
        }
    }

    private suspend fun exchange(listener: JoinListener, owner: BrowserAdmissionListener?): BrowserJoinState.Admitted? {
        try {
            while (!isFinal()) {
                currentCoroutineContext().ensureActive()
                _state.value = BrowserJoinState.ShowingCode(newRequest(listener.self))
                val channel = withTimeoutOrNull(JoinPolicy.QR_TTL_SEC.seconds) { listener.accept() } ?: continue
                val admitted = converse(channel, owner)
                if (admitted != null) return admitted
            }
            return null
        } finally {
            withContext(NonCancellable) { listener.close() }
        }
    }

    /** The person says the code here differs from the approver's. Stop only that comparison. */
    suspend fun codesDiffer() {
        val waiting = _state.value as? BrowserJoinState.Waiting ?: return
        val channel = conversation ?: return
        if (!_state.compareAndSet(waiting, BrowserJoinMachine.next(waiting, BrowserJoinEvent.CodeMismatch))) return
        runCatching { channel.send(JoinFrame.encode(JoinFrame.Mismatch)) }
        channel.close()
    }

    /** Close every accepted channel, including a stale welcome or cancellation during a receive. */
    private suspend fun converse(channel: JoinChannel, owner: BrowserAdmissionListener?): BrowserJoinState.Admitted? {
        conversation = channel
        val request = checkNotNull(_state.value).request
        val remainingSec = JoinPolicy.browserDeadlineSec(request) - nowSec()
        val admitted = try {
            withTimeoutOrNull(remainingSec.coerceAtLeast(0).seconds) {
                readDecision(channel, owner)
            }
        } finally {
            conversation = null
            withContext(NonCancellable) { channel.close() }
        }
        val waiting = _state.value as? BrowserJoinState.Waiting
        if (waiting != null) {
            val timeout = BrowserJoinEvent.Tick(JoinPolicy.browserDeadlineSec(request))
            _state.compareAndSet(waiting, BrowserJoinMachine.next(waiting, timeout))
        }
        return admitted
    }

    private suspend fun readDecision(channel: JoinChannel, owner: BrowserAdmissionListener?): BrowserJoinState.Admitted? {
        while (!isFinal()) {
            val text = channel.receive() ?: return null
            val event = eventOf(channel.remote, text)
            val current = _state.value ?: return null
            val next = event?.let { BrowserJoinMachine.next(current, it) }
            if (next == null || next === current) continue
            if (next is BrowserJoinState.Waiting) owner?.begin(next)
            if (next is BrowserJoinState.Admitted) {
                // Reserve the decision while persisting. The UI must not report success before storage.
                return next.takeIf { _state.compareAndSet(current, null) }
            }
            _state.compareAndSet(current, next)
        }
        return null
    }

    private fun eventOf(host: JoinNodeId, text: String): BrowserJoinEvent? = when (val frame = JoinFrame.decode(text)) {
        is JoinFrame.Welcome -> {
            val nonce = JoinNonce.parse(frame.nonce)
            val hostNonce = HostNonce.parse(frame.hostNonce)
            if (nonce == null || hostNonce == null) null else BrowserJoinEvent.Welcome(host, nonce, hostNonce)
        }
        is JoinFrame.Admitted -> BrowserJoinEvent.AdmittedBy(host)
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

/** Receives only transitions verified by [BrowserJoinMachine] for the current listener. */
internal interface BrowserAdmissionListener {
    fun begin(waiting: BrowserJoinState.Waiting)
    suspend fun commit(admitted: BrowserJoinState.Admitted)
    fun abandon()
}
