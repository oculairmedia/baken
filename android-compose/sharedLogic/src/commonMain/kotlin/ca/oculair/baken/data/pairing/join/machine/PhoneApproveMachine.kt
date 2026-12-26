package ca.oculair.baken.data.pairing.join.machine

import ca.oculair.baken.data.pairing.join.ComparisonCode
import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinFreshness
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.JoinPolicy
import ca.oculair.baken.data.pairing.join.JoinRequest
import ca.oculair.baken.data.pairing.join.JoinRequestCodec
import ca.oculair.baken.data.pairing.join.ParsedJoin

/** Why an approval on the phone ended without admitting the browser. */
enum class ApproveFailure {
    /** The scanned value is not a join QR, or is damaged. */
    NOT_A_JOIN_CODE,

    /** The QR is older than [JoinPolicy.QR_TTL_SEC]: the browser has drawn a new one. */
    EXPIRED,

    /** The QR is dated well ahead of this phone's clock: one of the two clocks is wrong. */
    CLOCK_WRONG,

    /** The host could not reach the browser through the relay. */
    BROWSER_UNREACHABLE,

    /** This phone's grant does not allow approving devices. */
    NOT_ALLOWED,

    /** The person told the browser its code differs from this phone's. */
    REFUSED_BY_BROWSER,

    /** Any other host refusal or transport failure. */
    HOST_ERROR,

    CANCELLED,
}

/**
 * The approving phone's sheet: [Scanned] (name, asking the host to start), [Confirming] (the code is
 * on both screens; the person picks access and approves), [Admitting] (sent), then [Done] or [Failed].
 */
sealed interface PhoneApproveState {
    data class Scanned(val request: JoinRequest) : PhoneApproveState

    /**
     * [host] is the host this phone is connected to; [code] must match the browser's screen; [pendingId] names
     * the host's pending sign-in for confirm and cancel.
     */
    data class Confirming(
        val request: JoinRequest, val host: JoinNodeId, val code: ComparisonCode, val pendingId: String,
    ) : PhoneApproveState

    data class Admitting(val request: JoinRequest, val host: JoinNodeId, val pendingId: String) : PhoneApproveState

    data class Done(val request: JoinRequest, val host: JoinNodeId) : PhoneApproveState

    data class Failed(val reason: ApproveFailure) : PhoneApproveState
}

/** What can happen on the phone. Host events are answers to its own admin calls. */
sealed interface PhoneApproveEvent {
    /** `pair.join.admit` succeeded: the host holds a pending sign-in and has welcomed the browser. */
    data class HostPending(val host: JoinNodeId, val hostNonce: HostNonce, val pendingId: String) : PhoneApproveEvent

    /** The person checked the codes and pressed Approve. */
    data object Approve : PhoneApproveEvent

    /** `pair.join.confirm` succeeded: the browser's grant is stored. */
    data object HostAdmitted : PhoneApproveEvent

    data class HostFailed(val reason: ApproveFailure) : PhoneApproveEvent

    data object Cancel : PhoneApproveEvent

    data class Tick(val nowSec: Long) : PhoneApproveEvent
}

/**
 * The phone side as pure functions. [start] turns a scan into the first state; [next] advances it.
 * Approve is only possible after the host is pending (so a code is on screen), the host's answers only
 * count in the state that asked for them, and final states never change.
 */
internal object PhoneApproveMachine {
    fun start(scanned: String, nowSec: Long): PhoneApproveState {
        val parsed = JoinRequestCodec.parse(scanned)
        if (parsed !is ParsedJoin.Valid) return PhoneApproveState.Failed(ApproveFailure.NOT_A_JOIN_CODE)
        return freshOr(parsed.request, nowSec, PhoneApproveState.Scanned(parsed.request))
    }

    fun next(state: PhoneApproveState, event: PhoneApproveEvent): PhoneApproveState = when {
        isFinal(state) -> state
        event is PhoneApproveEvent.Cancel -> PhoneApproveState.Failed(ApproveFailure.CANCELLED)
        event is PhoneApproveEvent.HostFailed -> PhoneApproveState.Failed(event.reason)
        else -> advance(state, event)
    }

    private fun isFinal(state: PhoneApproveState): Boolean = state is PhoneApproveState.Done || state is PhoneApproveState.Failed

    private fun advance(state: PhoneApproveState, event: PhoneApproveEvent): PhoneApproveState = when (state) {
        is PhoneApproveState.Scanned -> scanned(state, event)
        is PhoneApproveState.Confirming -> confirming(state, event)
        is PhoneApproveState.Admitting -> admitting(state, event)
        else -> state
    }

    private fun scanned(state: PhoneApproveState.Scanned, event: PhoneApproveEvent): PhoneApproveState = when (event) {
        is PhoneApproveEvent.HostPending ->
            PhoneApproveState.Confirming(
                state.request, event.host, ComparisonCode.of(event.host, state.request, event.hostNonce), event.pendingId,
            )
        is PhoneApproveEvent.Tick -> freshOr(state.request, event.nowSec, state)
        else -> state
    }

    private fun confirming(state: PhoneApproveState.Confirming, event: PhoneApproveEvent): PhoneApproveState = when (event) {
        PhoneApproveEvent.Approve -> PhoneApproveState.Admitting(state.request, state.host, state.pendingId)
        is PhoneApproveEvent.Tick -> freshOr(state.request, event.nowSec, state)
        else -> state
    }

    private fun admitting(state: PhoneApproveState.Admitting, event: PhoneApproveEvent): PhoneApproveState =
        if (event == PhoneApproveEvent.HostAdmitted) PhoneApproveState.Done(state.request, state.host) else state

    private fun freshOr(request: JoinRequest, nowSec: Long, fresh: PhoneApproveState): PhoneApproveState =
        when (JoinPolicy.check(request, nowSec)) {
            JoinFreshness.FRESH -> fresh
            JoinFreshness.EXPIRED -> PhoneApproveState.Failed(ApproveFailure.EXPIRED)
            JoinFreshness.FROM_THE_FUTURE -> PhoneApproveState.Failed(ApproveFailure.CLOCK_WRONG)
        }
}
