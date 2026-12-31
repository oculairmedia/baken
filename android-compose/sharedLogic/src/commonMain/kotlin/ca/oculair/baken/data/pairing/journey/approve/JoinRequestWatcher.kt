package ca.oculair.baken.data.pairing.journey.approve

import ca.oculair.baken.data.pairing.join.ComparisonCode
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.NearbyJoinAdminWire
import ca.oculair.baken.data.pairing.join.machine.ApproveFailure
import ca.oculair.baken.data.pairing.join.machine.JoinApproval
import ca.oculair.baken.data.pairing.nearby.join.NearbyApproval
import ca.oculair.baken.data.pairing.nearby.join.NearbyApprovalState
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.rpcwire.AdminRpcErrors
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the approving device chooses for the new one: the prototype's three-way access switch. */
enum class JoinAccessChoice(val access: JoinAccess) {
    /** The owner's default for their own new device. Never admin: a join grants no more. */
    EVERYTHING(JoinAccess.DESKTOP),
    CHAT_ONLY(JoinAccess.CHAT),

    /** Everything, but only for the agents picked. */
    PICK_AGENTS(JoinAccess.DESKTOP),
}

/** The "<device> wants to join" card on a device that already has access. */
sealed interface JoinRequestCard {
    /** Nothing is asking. */
    data object None : JoinRequestCard

    /** [name] asks to join; both screens show [code]. */
    data class Asking(val name: String, val code: ComparisonCode) : JoinRequestCard

    /** The decision is on its way to your Baken. */
    data object Working : JoinRequestCard

    /** [name] was added. */
    data class Added(val name: String) : JoinRequestCard

    /**
     * The approver picked agents but its Baken cannot apply a pick in the admission: nothing is confirmed as picked,
     * and the request stays open so the person can choose Everything or Chat only instead.
     */
    data class PickNeedsUpdate(val name: String, val code: ComparisonCode) : JoinRequestCard

    /** "Not me": the request was turned away and nothing was added. */
    data object Dismissed : JoinRequestCard

    /**
     * The decision did not go through: [notAllowed] when this device may not add others, [ended] when the request
     * had already ended on the other device. Otherwise whether it went through is unknown: check Devices.
     */
    data class Failed(val notAllowed: Boolean, val ended: Boolean = false) : JoinRequestCard
}

/**
 * Shows a device that already has access, unprompted, that another one wants to join (journey 1): it asks your
 * Baken for waiting join requests on connection and invalidation, takes the first one so both screens show the same code, and
 * leaves the decision to the person. Nothing is approved without Approve. A device that may not add others stops
 * asking at the first refusal and never shows a card.
 */
class JoinRequestWatcher(
    rpc: AdminRpcInvoker,
    private val interval: Duration = DEFAULT_INTERVAL,
    /**
     * This device's own monotonic time in seconds, only ever compared with itself: a claim is timed out from the moment
     * it was claimed for the [NearbyApprovalClaim.expiresInSec] the host still waited then.
     */
    private val elapsedSec: () -> Long = { 0L },
    /** Whether the connected Baken applies picked agents in the admission (it advertises it). */
    private val canPickAgents: () -> Boolean = { true },
) {
    private var lastFailure: ApproveFailure? = null

    /** Your Baken has no nearby joins (a host without them answers "Unknown method"). */
    private var unsupported = false
    private val approval = NearbyApproval { method, params ->
        try {
            rpc.invoke(method, params)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            // Any refusal is remembered for its reason and passed on: NearbyApproval shows it as an error.
            lastFailure = JoinApproval.failureOf(failure)
            unsupported = unsupported || AdminRpcErrors.isUnknownMethod(failure.message)
            throw failure
        }
    }
    private val _card = MutableStateFlow<JoinRequestCard>(JoinRequestCard.None)
    val card: StateFlow<JoinRequestCard> = _card.asStateFlow()

    /**
     * Legacy fallback: looks for requests each minute while [available] (connected to a Baken that takes nearby joins) until
     * cancelled. A refusal ("may not add others", or a Baken without joins) stops the asking only for that connection:
     * once [available] goes false and true again (disconnected, or switched to another host) it starts afresh.
     */
    suspend fun watch(available: () -> Boolean = { true }) {
        watchWithActivity(available = available)
    }

    /** Follow each transport and connection epoch, cancelling the old subscription before the next snapshot. */
    suspend fun watchHosts(transports: Flow<IChannelTransport?>) {
        transports.distinctUntilChanged().collectLatest { transport ->
            transport?.state?.map { state ->
                (state as? ChannelTransportState.Connected)?.let { it.sessionId to it.connectionEpoch }
            }?.distinctUntilChanged()?.collectLatest { connection ->
                if (connection != null) watchConnected(transport)
            }
        }
    }

    private suspend fun watchConnected(transport: IChannelTransport) {
        val features = transport.hostCapabilities
        if (NearbyJoinAdminWire.CAPABILITY !in features) return
        unsupported = false
        try {
            if (NearbyJoinAdminWire.PUSH_CAPABILITY in features) {
                watchPushes(transport.events.mapNotNull { frame ->
                    if (frame is ServerFrame.Unknown && frame.type == NearbyJoinAdminWire.PUSH_FRAME) Unit else null
                })
            } else {
                watch()
            }
        } finally {
            dropEnded(connected = false)
        }
    }

    /** Subscribe before the snapshot; keep a pending invalidation while a claim or decision is in flight. */
    internal suspend fun watchPushes(pushes: Flow<Unit>) = coroutineScope {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val subscription = launch(start = CoroutineStart.UNDISPATCHED) {
            pushes.collect { changes.trySend(Unit) }
        }
        try {
            followRequests(changes)
        } finally {
            subscription.cancel()
        }
    }

    /** Looks once, then again after each decision, after each of [changes], and after a read that failed. */
    private suspend fun followRequests(changes: Channel<Unit>) {
        var retry = interval
        awaitNoCard()
        while (lookOnce()) {
            // After a decision, look again at once: another request may have waited behind this one without a new push.
            if (_card.value.open()) awaitDecision() else retry = awaitChange(changes, retry)
            awaitNoCard()
        }
    }

    /**
     * Waits for the next of [changes], and returns the pause to use after the next failure. A read that failed may have
     * hidden a request whose push will not come twice, so then the wait ends after [retry] at the latest.
     */
    private suspend fun awaitChange(changes: Channel<Unit>, retry: Duration): Duration {
        if (lastFailure == null) {
            changes.receive()
            return interval
        }
        withTimeoutOrNull(retry) { changes.receive() }
        return minOf(retry * 2, IDLE_INTERVAL)
    }

    private suspend fun awaitNoCard() {
        card.first { it == JoinRequestCard.None }
    }

    private suspend fun awaitDecision() {
        while (_card.value.open()) {
            delay(interval)
            dropEnded()
        }
    }

    /** Legacy hosts only: idle reads are spaced a full minute apart. */
    internal suspend fun watchWithActivity(
        available: () -> Boolean = { true },
        fastPoll: () -> Boolean = { false },
    ) {
        var refused = false
        while (true) {
            val connected = available()
            if (!connected) {
                refused = false
                unsupported = false
            }
            dropEnded(connected)
            if (!refused && shouldLook(connected)) refused = !lookOnce()
            val mayRest = !refused && shouldLook(connected) && lastFailure == null
            waitUntilNextLook(if (mayRest) IDLE_INTERVAL else interval, available, fastPoll)
        }
    }

    private suspend fun waitUntilNextLook(
        wait: Duration,
        available: () -> Boolean,
        fastPoll: () -> Boolean,
    ) {
        var remaining = if (fastPoll()) minOf(wait, interval) else wait
        while (remaining > Duration.ZERO) {
            val step = minOf(remaining, interval)
            delay(step)
            remaining -= step
            if (!available() || fastPoll()) return
        }
    }

    /** Ask only while connected to a Baken that takes joins and no card is up. */
    private fun shouldLook(connected: Boolean): Boolean = connected && _card.value == JoinRequestCard.None

    /**
     * Takes an asking card down once its claim has ended: the host stopped waiting (the request expired or the other
     * device gave up), or this device is no longer connected to a Baken that takes joins. Later requests then show.
     */
    fun dropEnded(connected: Boolean = true) {
        if (!_card.value.open()) return
        val deadline = claimDeadlineSec
        val expired = deadline != null && elapsedSec() >= deadline
        if (expired || !connected) close()
    }

    /** When, on this device's own clock, the host stops waiting for the shown claim; null when it did not say. */
    private var claimDeadlineSec: Long? = null

    /** One look: false when this device may not add others, or your Baken takes no joins, and should stop asking. */
    suspend fun lookOnce(): Boolean {
        lastFailure = null
        approval.load()
        val waiting = (approval.state.value as? NearbyApprovalState.Requests)?.requests?.firstOrNull()
        // The host counts its remaining time from when it answers; starting ours when the claim is sent keeps the
        // round trip on the safe side, so this card never outlives the host's wait.
        val sentAt = elapsedSec()
        if (waiting != null) approval.claim(waiting.id)
        when (val state = approval.state.value) {
            is NearbyApprovalState.Comparing -> {
                claimDeadlineSec = state.claim.expiresInSec.takeIf { it > 0L }?.let { sentAt + it }
                _card.value = JoinRequestCard.Asking(state.claim.name, state.claim.comparisonCode)
            }
            is NearbyApprovalState.Error -> {
                approval.dismiss()
                if (lastFailure == ApproveFailure.NOT_ALLOWED || unsupported) return false
            }
            else -> approval.dismiss()
        }
        return true
    }

    /** Approve with [choice]; [agentIds] are the agents picked when [choice] is [JoinAccessChoice.PICK_AGENTS]. */
    suspend fun approve(choice: JoinAccessChoice, agentIds: Set<String> = emptySet()) {
        if (_card.value !is JoinRequestCard.Asking) return
        val asking = _card.value as JoinRequestCard.Asking
        if (choice == JoinAccessChoice.PICK_AGENTS && !canPickAgents()) {
            // Never send a pick the host would ignore: the device would be admitted wider than chosen.
            _card.value = JoinRequestCard.PickNeedsUpdate(asking.name, asking.code)
            return
        }
        lastFailure = null
        _card.value = JoinRequestCard.Working
        val picked = agentIds.takeIf { choice == JoinAccessChoice.PICK_AGENTS && it.isNotEmpty() }
        approval.approve(choice.access, picked)
        _card.value = when (val state = approval.state.value) {
            is NearbyApprovalState.Confirmed -> JoinRequestCard.Added(state.name)
            is NearbyApprovalState.PickNotApplied -> JoinRequestCard.Failed(notAllowed = false)
            else -> failed()
        }
    }

    /** Back from "needs an update" to the same request, to choose Everything or Chat only. */
    fun choose() {
        val waiting = _card.value as? JoinRequestCard.PickNeedsUpdate ?: return
        _card.value = JoinRequestCard.Asking(waiting.name, waiting.code)
    }

    /** "Not me": turn the request away. */
    suspend fun notMe() {
        if (!_card.value.open()) return
        _card.value = JoinRequestCard.Working
        approval.reject()
        _card.value = if (approval.state.value is NearbyApprovalState.Rejected) JoinRequestCard.Dismissed else failed()
    }

    /** A decision that did not go through: not allowed, the request already ended, or something else. */
    private fun failed(): JoinRequestCard.Failed = JoinRequestCard.Failed(
        notAllowed = lastFailure == ApproveFailure.NOT_ALLOWED,
        ended = lastFailure == ApproveFailure.EXPIRED || lastFailure == ApproveFailure.BROWSER_UNREACHABLE,
    )

    /** Closes a finished card and goes back to looking. */
    fun close() {
        approval.dismiss()
        _card.value = JoinRequestCard.None
    }

    /** A request still waiting on this person: asking, or asking again after a pick the Baken cannot apply. */
    private fun JoinRequestCard.open(): Boolean = this is JoinRequestCard.Asking || this is JoinRequestCard.PickNeedsUpdate

    companion object {
        val DEFAULT_INTERVAL: Duration = 3.seconds
        internal val IDLE_INTERVAL: Duration = 60.seconds
    }
}
