package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.PairingFlow
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.composition.PairingComposition
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.nearby.NearbyHost
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscovery
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryState
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequester
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What a platform gives the first-open journey: whether this is the device's first open, the pairing services it
 * joins with, and how it becomes the first device or connects to its own server. Everything else is shared.
 */
interface FirstOpenPorts {
    /** Optional setup service for this platform. */
    val firstAgent: FirstAgentPorts? get() = null
    /** True on a device that has never been set up: no Baken joined, no server chosen. */
    val firstOpen: Boolean

    /** This device's identity, paired-host store and (where the platform has it) nearby discovery. */
    val pairing: PairingPorts

    /** Whether this device can run Baken itself and so become the first one. */
    val canSetUpHere: Boolean

    /**
     * Makes this device the first one of a new Baken (the owner's call for "Set up Baken here"), running [model] on the
     * device: a model from [models] that is already downloaded, or null where the platform needs none.
     */
    suspend fun setUpHere(model: SetUpModel? = null)

    /** The on-device models setup can run, where this device runs its agents on a model it holds; null otherwise. */
    val models: SetUpModels? get() = null

    /** "I run my own server": saves [address] as the server and switches to it. */
    suspend fun connect(address: String)

    /** A pairing link opened from outside the app before it was set up, taken once; null when there is none. */
    fun takePendingLink(): String? = null

    /** Ticks when such a link arrives while the journey shows (a link opened again with the app already up). */
    val linkArrivals: Flow<Int> get() = emptyFlow()
}

/**
 * The first open over its [ports]: the shared [FirstOpenMachine] driven by the person's choices, the nearby join
 * (this device asks your other devices to let it in) and the invite link (scan with a camera when [canScan], or paste).
 */
class FirstOpenJourney(private val ports: FirstOpenPorts, canScan: Boolean = true) {
    private val discovery: NearbyHostDiscovery? = ports.pairing.nearbyHostDiscovery?.let(::NearbyHostDiscovery)
    private val machine = FirstOpenMachine(canListen = discovery != null, canScan = canScan)
    private val _step = MutableStateFlow<FirstOpenStep>(FirstOpenStep.Welcome)
    val step: StateFlow<FirstOpenStep> = _step.asStateFlow()

    /** State machine shared by the setup screens. */
    val agent = ports.firstAgent?.let { FirstAgentJourney(it) { _step.value = FirstOpenStep.Done } }

    /** Restore an unfinished setup if first open is still on Welcome. */
    suspend fun resumeAgent() {
        if (!ports.canSetUpHere || step.value != FirstOpenStep.Welcome) return
        val setup = ports.firstAgent ?: return
        val chat = setup.recoverChat()
        val provider = setup.resumeProvider()
        if (chat == null && provider == null) return
        if (!_step.compareAndSet(FirstOpenStep.Welcome, FirstOpenStep.BuildAgent)) return
        if (chat != null) agent?.restore(chat) else agent?.connected(checkNotNull(provider))
    }

    /** Ticks for each pairing link that opens the app (the first one already there): take it with [takePendingLink]. */
    val linkArrivals: Flow<Int> = ports.linkArrivals.onStart { emit(0) }

    /** The scan-or-paste join, the same flow the scanner uses. */
    val link: PairingFlow = PairingComposition(ports.pairing).joinFlow()

    private var requester: NearbyRequester? = null

    fun send(event: FirstOpenEvent) {
        if (event is FirstOpenEvent.CodesMatch) requester?.confirmCode(event.code)
        var before: FirstOpenStep = FirstOpenStep.Welcome
        val after = _step.updateAndGet { current ->
            before = current
            machine.next(current, event)
        }
        if (before != after) left(before, after)
    }

    /** What leaving [before] for [after] ends: a link pairing the old screen started. */
    private fun left(before: FirstOpenStep, after: FirstOpenStep) {
        when {
            // Arriving on a fallback: a link that already failed belongs to an earlier attempt, so start clean.
            !before.linking() && after.linking() && link.state.value is PairingState.Failed -> link.reset()
            // Leaving the fallbacks withdraws a link pairing that has not committed, so the active Baken never changes
            // behind another screen; one that already committed finishes and still moves the journey on.
            before.linking() && !after.linking() -> link.cancel()
        }
    }


    private fun FirstOpenStep.linking() = this == FirstOpenStep.ScanCode || this == FirstOpenStep.PasteLink

    /**
     * While this device is listening: looks for one of your devices nearby and asks it to let this one in, asking for
     * chat only (the approving device chooses the access). Ends when that device answers or nobody does.
     */
    suspend fun listen() {
        val search = discovery ?: return
        val host = withTimeoutOrNull(SEARCH_MS.toLong()) { firstHost(search) }
        val asking = host?.let { candidate ->
            runCatching { ports.pairing.requesterFor(candidate) }.getOrNull()
        }
        val target = host?.peer?.value?.let(JoinNodeId::parse)
        if (asking == null || target == null) return send(FirstOpenEvent.NothingNearby)
        requester = asking
        coroutineScope {
            val follow = launch { asking.state.collect { send(FirstOpenEvent.Nearby(it)) } }
            try {
                asking.request(target, JoinAccess.CHAT)
            } finally {
                follow.cancel()
                send(FirstOpenEvent.Nearby(asking.state.value))
            }
        }
    }

    /** Follows the scanned or pasted link for as long as the journey shows. */
    suspend fun followLink() {
        link.state.collect { state ->
            // A prompt that settled with a queued link behind it hands over to that link: its own failure no longer
            // ends the journey. When the queue drains on a failure, that failure is what the screen hears.
            links.settled(state)?.let { send(FirstOpenEvent.Link(it, ignoredLinks = links.ignored)) }
        }
    }


    /**
     * "Set up Baken here" -> Continue. Where this device runs its agents on a model it holds, it first needs one, so
     * Continue goes to choosing a model and setup finishes only with a downloaded one ([setUpWith]).
     */
    suspend fun setUpHere() {
        when {
            !ports.canSetUpHere -> return
            agent != null -> send(FirstOpenEvent.BuildAgent)
            ports.models != null -> send(FirstOpenEvent.ChooseModel)
            else -> finishSetUp { ports.setUpHere() }
        }
    }

    /** Finishes setting up here on [model]; a model not yet downloaded never completes setup. */
    suspend fun setUpWith(model: SetUpModel) {
        if (model.state !is SetUpModel.State.Ready) return
        finishSetUp { ports.setUpHere(model) }
    }

    /** Advanced -> Connect: this device uses the server at [address]. */
    suspend fun connect(address: String) = finishSetUp { ports.connect(address.trim()) }

    /**
     * Runs one setup [step]: saving the backend this device will use. A save that has started always finishes (a half
     * stored config would leave the device behind Welcome with a backend chosen), and a stored one is done wherever the
     * person has gone since. A failure reaches only the screen that started it; after Back it changes nothing.
     */
    private suspend fun finishSetUp(step: suspend () -> Unit) {
        val started = _step.value
        val done = withContext(NonCancellable) {
            try {
                step()
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
        _step.update { current ->
            when {
                done -> FirstOpenStep.Done
                current == started -> machine.next(current, FirstOpenEvent.SetUpFailed)
                else -> current
            }
        }
    }

    /**
     * A link opened from outside the app before setup: the journey opens on pasting it, stopped at the trust prompt
     * (nothing is dialled until the person confirms). Without one it stays on Welcome.
     */
    fun takePendingLink() {
        if (agent?.draft?.value?.page == ca.oculair.baken.data.pairing.journey.agent.SetupPage.CREATING) return
        if (step.value == FirstOpenStep.Done) return
        val pending = ports.takePendingLink() ?: return
        // A link after the pairing succeeded is only counted; "You're in" learns how many were ignored.
        if (!links.offer(pending)) send(FirstOpenEvent.LinkIgnored(links.ignored))
    }

    /** Opened links, one trust prompt at a time. */
    private val links = LinkQueue(link) { send(FirstOpenEvent.PasteInstead) }


    /** "The codes are different": stops the request; nothing is joined. */
    suspend fun codesDiffer() {
        send(FirstOpenEvent.CodesDiffer)
        withContext(NonCancellable) { requester?.cancel() }
    }

    private suspend fun firstHost(search: NearbyHostDiscovery): NearbyHost? = try {
        var state = search.search(SEARCH_MS)
        var found: NearbyHost? = null
        while (found == null && state is NearbyHostDiscoveryState.Searching) {
            found = state.hosts.firstOrNull()
            if (found == null) state = search.next()
        }
        found
    } finally {
        withContext(NonCancellable) { search.close() }
    }

    private companion object {
        /** How long to look for your devices before saying none answered. */
        const val SEARCH_MS = 10_000
    }
}

/**
 * Pairing links opened from outside the app, shown one trust prompt at a time: a link that arrives while another prompt
 * is open (or pairing) waits its turn and never replaces the prompt under the person. The queue advances from each
 * link's own result, so links that fail the same way one after another (two expired codes) never stall it, and the
 * failure it drains on is reported. Once a pairing succeeds the device is set up ([setUp], kept for good, whatever the
 * pairing flow shows later): links still waiting, and any that arrive after, are dropped, and [ignored] says how many.
 */
private class LinkQueue(private val flow: PairingFlow, private val onShow: () -> Unit) {
    private val waiting = ArrayDeque<String>()

    /** A pairing succeeded: this device is set up, and no later link may open a prompt. */
    private var setUp = false

    /** Links dropped because a pairing succeeded before or while they waited. */
    var ignored = 0
        private set

    /** Takes [pending]: shown now, queued behind the open prompt, or (false) ignored because the device is set up. */
    fun offer(pending: String): Boolean {
        if (setUp) {
            ignored += 1
            return false
        }
        if (flow.state.value.free()) showNext(pending) else waiting += pending
        return true
    }

    /**
     * The flow moved to [state]. Answers what the journey should hear, or null when nothing: a pairing that succeeded
     * sets the device up and drops the rest; one that settled without pairing (cancelled or failed) hands the prompt
     * to the next waiting link, and when the waiting links all fail at once the last failure is heard instead.
     */
    fun settled(state: PairingState): PairingState? {
        if (setUp) return null
        if (state is PairingState.Paired) {
            setUp = true
            ignored += waiting.size
            waiting.clear()
            return state
        }
        val next = waiting.takeIf { state.free() }?.removeFirstOrNull() ?: return state
        return showNext(next).takeIf { it is PairingState.Failed }
    }

    /**
     * Shows [pending]; a link whose own submission fails straight away (expired, damaged) settles at once, so the next
     * one is shown from that result rather than from a state change that equal failures never emit. Answers the last
     * submission's result: a prompt, or the failure the queue drained on.
     */
    private fun showNext(pending: String): PairingState {
        var next: String? = pending
        var result: PairingState = flow.state.value
        while (next != null) {
            onShow()
            // Straight to the confirm step: the trust prompt for this link's host.
            result = flow.submit(next)
            next = if (result is PairingState.Failed) waiting.removeFirstOrNull() else null
        }
        return result
    }

    private fun PairingState.free() = this is PairingState.Idle || this is PairingState.Failed
}

/** An offline host must not stop the welcome screen from opening. */
private suspend fun FirstAgentPorts.recoverChat() = try {
    pendingChat()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
