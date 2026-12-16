package com.letta.mobile.data.voice.alba.lease

import com.letta.mobile.data.voice.alba.client.AlbaException
import com.letta.mobile.data.voice.alba.client.AlbaSidecar
import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.LeaseDenial
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.LeaseFocus
import com.letta.mobile.data.voice.alba.wire.LeaseOp
import com.letta.mobile.data.voice.alba.wire.LeaseResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What this device knows about the lease. */
sealed interface LeaseState {
    /** The device holds no lease; [focus] says who does, as last heard. */
    data class Free(
        /** Who owns the lease, as last heard; [LeaseFocus.NONE] before the first answer. */
        val focus: LeaseFocus = LeaseFocus.NONE,
    ) : LeaseState

    /** The device owns the lease under [epoch]. */
    data class Held(
        /** The fencing epoch every request must carry. */
        val epoch: LeaseEpoch,
    ) : LeaseState
}

/** Why the device stopped owning the lease. */
enum class LeaseLossReason {
    /** Another device was selected. */
    TAKEN_OVER,

    /** Nothing renewed it within the TTL (or the sidecar forgot it). */
    EXPIRED,

    /** A request or socket was refused as fenced. */
    FENCED,

    /** This device released it. */
    RELEASED,
}

/** How an explicit select ended. */
enum class SelectOutcome {
    /** This device now owns the lease. */
    GRANTED,

    /** The sidecar answered but did not grant it. */
    REFUSED,

    /** The sidecar could not be asked. */
    UNREACHABLE,
}

/** The result of asking for a turn. */
sealed interface TurnClaim {
    /** The turn is this device's; carry [epoch]. */
    data class Granted(
        /** The epoch to carry. */
        val epoch: LeaseEpoch,
    ) : TurnClaim

    /** The turn was refused; the capture is discarded silently. */
    data class Denied(
        /** Why. */
        val reason: LeaseDenial,
    ) : TurnClaim

    /** The sidecar could not be asked. */
    data class Unreachable(
        /** The failure. */
        val error: AlbaException,
    ) : TurnClaim
}

/** How often the lease is renewed. */
data class LeaseCadence(
    /** While a turn or call is in progress. */
    val inTurn: Duration = 1.seconds,
    /** While only armed. */
    val armed: Duration = 5.seconds,
)

/**
 * This device's side of the sidecar's lease: one owner per group, a fencing epoch, and the
 * heartbeat that keeps it. [select] and [turn] come from user acts and wakes; [release] when
 * hands-free turns off. A 409 on renew, or [fence] from a socket close, drops the epoch and
 * reports it through [losses]: everything bound to the old epoch must stop.
 *
 * The renew loop runs on [scope]; its cadence is [cadence] (1 s in a turn, 5 s armed).
 */
class DeviceLease(
    private val sidecar: AlbaSidecar,
    /** This install's id. */
    val device: AlbaDeviceId,
    private val scope: CoroutineScope,
    private val cadence: LeaseCadence = LeaseCadence(),
    private val onLoss: (LeaseLossReason) -> Unit = {},
) {
    private val mutableState = MutableStateFlow<LeaseState>(LeaseState.Free())
    private var renewer: Job? = null
    private var inTurn = false

    /** The current state. */
    val state: StateFlow<LeaseState> = mutableState.asStateFlow()

    /** The epoch held, or null. */
    val epoch: LeaseEpoch? get() = (mutableState.value as? LeaseState.Held)?.epoch

    /** Takes the lease for this device (an explicit user act). */
    suspend fun select(): SelectOutcome {
        val reply = try {
            sidecar.lease(LeaseOp.SELECT, device, null).body
        } catch (error: CancellationException) {
            throw error
        } catch (error: AlbaException) {
            return SelectOutcome.UNREACHABLE
        }
        val granted = reply.epoch?.takeIf { reply.granted == true } ?: return SelectOutcome.REFUSED
        hold(granted)
        return SelectOutcome.GRANTED
    }

    /** Asks for the turn of a wake or follow-up. A refusal while holding drops the epoch. */
    suspend fun turn(): TurnClaim {
        val reply = try {
            sidecar.lease(LeaseOp.TURN, device, epoch)
        } catch (error: CancellationException) {
            throw error
        } catch (error: AlbaException) {
            return TurnClaim.Unreachable(error)
        }.body
        if (reply.granted == true && reply.epoch != null) {
            hold(reply.epoch)
            return TurnClaim.Granted(reply.epoch)
        }
        if (epoch != null) lose(LeaseLossReason.TAKEN_OVER, reply.focus)
        else mutableState.value = LeaseState.Free(reply.focus)
        return TurnClaim.Denied(reply.denial ?: LeaseDenial.STANDBY)
    }

    /** Polls who owns the lease, for a standby device's status line. */
    suspend fun poll(): LeaseFocus? {
        val reply = call(LeaseOp.STATE, epoch) ?: return null
        if (epoch == null) mutableState.value = LeaseState.Free(reply.focus)
        return reply.focus
    }

    /** Releases the lease (hands-free off). A failure to reach the sidecar is ignored: the TTL covers it. */
    suspend fun release() {
        val held = epoch
        stopRenewing()
        mutableState.value = LeaseState.Free()
        if (held == null) return
        try {
            sidecar.lease(LeaseOp.RELEASE, device, held)
        } catch (error: CancellationException) {
            throw error
        } catch (error: AlbaException) {
            // The lease expires on its own one TTL after the last renew.
        }
        onLoss(LeaseLossReason.RELEASED)
    }

    /** A request or socket was refused as fenced (HTTP 409 or close code 4409): stop everything bound to the epoch. */
    fun fence() {
        if (epoch != null) lose(LeaseLossReason.FENCED, LeaseFocus.OTHER)
    }

    /** Switches the renew cadence: [active] while a turn or call is in progress, slower while armed. */
    fun setInTurn(active: Boolean) {
        inTurn = active
    }

    /** Stops renewing without telling the sidecar (the scope is ending). */
    fun stopRenewing() {
        renewer?.cancel()
        renewer = null
    }

    private fun hold(epoch: LeaseEpoch) {
        mutableState.value = LeaseState.Held(epoch)
        if (renewer?.isActive != true) renewer = scope.launch { renewLoop() }
    }

    private suspend fun renewLoop() {
        while (true) {
            delay(if (inTurn) cadence.inTurn else cadence.armed)
            val held = epoch ?: return
            val reply = try {
                sidecar.lease(LeaseOp.RENEW, device, held)
            } catch (error: CancellationException) {
                throw error
            } catch (error: AlbaException) {
                continue
            }
            if (reply.body.ok != true && epoch == held) {
                lose(if (reply.body.focus == LeaseFocus.OTHER) LeaseLossReason.TAKEN_OVER else LeaseLossReason.EXPIRED, reply.body.focus)
                return
            }
        }
    }

    private fun lose(reason: LeaseLossReason, focus: LeaseFocus) {
        stopRenewing()
        mutableState.value = LeaseState.Free(focus)
        onLoss(reason)
    }

    private suspend fun call(op: LeaseOp, epoch: LeaseEpoch?): LeaseResponse? = try {
        sidecar.lease(op, device, epoch).body
    } catch (error: CancellationException) {
        throw error
    } catch (error: AlbaException) {
        null
    }
}
