package ca.oculair.baken.data.pairing.join.machine

import ca.oculair.baken.data.pairing.join.ComparisonCode
import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.JoinNonce
import ca.oculair.baken.data.pairing.join.JoinPolicy
import ca.oculair.baken.data.pairing.join.JoinRequest

/** Why a browser's join ended without signing in. */
enum class JoinRefusal {
    /** The host said no (the phone cancelled, or the approval was refused). */
    HOST_REFUSED,

    /** The person said the code on this browser differs from the phone's. */
    CODE_MISMATCH,
}

/**
 * The joining browser's screen. [ShowingCode] is the QR; [Waiting] shows the comparison code once a
 * host has dialled in with a welcome; [Admitted], [Expired] and [Refused] are final.
 */
sealed interface BrowserJoinState {
    val request: JoinRequest

    data class ShowingCode(override val request: JoinRequest) : BrowserJoinState

    /** [host] is the QUIC-proven dialler of the welcome; only it can admit or refuse this browser. */
    data class Waiting(override val request: JoinRequest, val host: JoinNodeId, val code: ComparisonCode) : BrowserJoinState

    /** Signed in: the browser keeps [host] as its backend and dials it with its own identity. */
    data class Admitted(override val request: JoinRequest, val host: JoinNodeId) : BrowserJoinState

    data class Expired(override val request: JoinRequest) : BrowserJoinState

    data class Refused(override val request: JoinRequest, val reason: JoinRefusal) : BrowserJoinState
}

/** What can happen to a joining browser. Host events carry the handshake-proven sender. */
internal sealed interface BrowserJoinEvent {
    /** A host dialled in on the join protocol and echoed this QR's nonce. */
    data class Welcome(val host: JoinNodeId, val echoedNonce: JoinNonce, val hostNonce: HostNonce) : BrowserJoinEvent

    data class AdmittedBy(val host: JoinNodeId) : BrowserJoinEvent

    data class RefusedBy(val host: JoinNodeId) : BrowserJoinEvent

    /** The person pressed "the codes are different". */
    data object CodeMismatch : BrowserJoinEvent

    data class Tick(val nowSec: Long) : BrowserJoinEvent
}

/**
 * The browser side as a pure function. Rules: only the first welcome that echoes this QR's nonce is
 * taken (a second host, or a stale QR's welcome, changes nothing); only the host that sent the welcome
 * can admit or refuse; past [JoinPolicy.browserDeadlineSec] a non-final join expires; final states never
 * change.
 */
internal object BrowserJoinMachine {
    fun next(state: BrowserJoinState, event: BrowserJoinEvent): BrowserJoinState = when (state) {
        is BrowserJoinState.ShowingCode -> showing(state, event)
        is BrowserJoinState.Waiting -> waiting(state, event)
        else -> state
    }

    private fun showing(state: BrowserJoinState.ShowingCode, event: BrowserJoinEvent): BrowserJoinState = when (event) {
        is BrowserJoinEvent.Welcome -> welcomed(state, event)
        is BrowserJoinEvent.Tick -> expiredOr(state, event.nowSec)
        else -> state
    }

    private fun welcomed(state: BrowserJoinState.ShowingCode, event: BrowserJoinEvent.Welcome): BrowserJoinState {
        if (event.echoedNonce != state.request.nonce) return state
        return BrowserJoinState.Waiting(state.request, event.host, ComparisonCode.of(event.host, state.request, event.hostNonce))
    }

    private fun waiting(state: BrowserJoinState.Waiting, event: BrowserJoinEvent): BrowserJoinState = when (event) {
        is BrowserJoinEvent.AdmittedBy -> if (event.host == state.host) BrowserJoinState.Admitted(state.request, state.host) else state
        is BrowserJoinEvent.RefusedBy -> if (event.host == state.host) refused(state, JoinRefusal.HOST_REFUSED) else state
        BrowserJoinEvent.CodeMismatch -> refused(state, JoinRefusal.CODE_MISMATCH)
        is BrowserJoinEvent.Tick -> expiredOr(state, event.nowSec)
        is BrowserJoinEvent.Welcome -> state
    }

    private fun refused(state: BrowserJoinState, reason: JoinRefusal): BrowserJoinState = BrowserJoinState.Refused(state.request, reason)

    private fun expiredOr(state: BrowserJoinState, nowSec: Long): BrowserJoinState =
        if (nowSec >= JoinPolicy.browserDeadlineSec(state.request)) BrowserJoinState.Expired(state.request) else state
}
