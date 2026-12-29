package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.holder.HolderLifecycleTurn
import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.controller.node.iroh.holder.HolderLifecycle
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.controller.AppServerControllerState
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject

/** Only lifecycle writer. The mutex covers selection and enqueue, never network I/O. */
internal class HostLifecycle(
    private val scope: CoroutineScope,
    private val writes: ObserverWriteQueue,
    private val heldAway: suspend (AppServerRuntimeScope) -> Boolean = { false },
    private val initiators: (AppServerRuntimeScope) -> List<NodeTurn> = { emptyList() },
) {
    /** Reads durable holder state lazily when a phone follows a conversation after restart. */
    var openHolders: (AppServerRuntimeScope) -> List<HolderLifecycleTurn> = { emptyList() }
    private val remote = HolderLifecycle<AppServerRuntimeScope>()

    val holder = HolderEvents()

    /** All callbacks enter the same host lifecycle mutex, including journal notifications. */
    inner class HolderEvents {
        suspend fun holderAccepted(
            input: AppServerCommand.Input,
            endOf: (AppServerRuntimeScope, String) -> Boolean?,
            enqueueReply: () -> Unit,
        ) = lock.withLock {
            val turn = input.holderLifecycleTurn() ?: return@withLock enqueueReply()
            val key = input.runtime.copy(actingUserId = null)
            if (!remote.start(key, turn)) return@withLock enqueueReply()
            syncing.remove(key)?.cancel()
            leases.remove(key)
            awaitingEnd.remove(key)
            if (remote.active(key) == turn) publish(key, turn.running())
            enqueueReply()
            settleHolder(key, endOf)
        }

        suspend fun holderChanged(key: AppServerRuntimeScope, endOf: (AppServerRuntimeScope, String) -> Boolean?) = lock.withLock {
            settleHolder(key, endOf)
        }

        suspend fun localInput(key: AppServerRuntimeScope) = lock.withLock {
            if (remote.remove(key.copy(actingUserId = null))) invalidate(key.copy(actingUserId = null))
        }

        private suspend fun settleHolder(key: AppServerRuntimeScope, endOf: (AppServerRuntimeScope, String) -> Boolean?) {
            remote.drain(key, endOf) { turn, end ->
                publish(key, turn.ended(key, end))
                state[key] = IDLE
                remote.active(key)?.let { publish(key, it.running()) }
            }
        }
    }

    private val lock = Mutex()
    private val state = mutableMapOf<AppServerRuntimeScope, JsonObject>()
    private val tails = mutableMapOf<AppServerRuntimeScope, ArrayDeque<HeldLifecycleFrame>>()
    private val holders = mutableMapOf<AppServerRuntimeScope, MutableSet<LifecycleHolder>>()
    private val permits = Semaphore(4)
    private var wave = SupervisorJob(scope.coroutineContext[Job])
    val journals = java.util.concurrent.ConcurrentHashMap.newKeySet<AppServerRuntimeScope>()
    private val leases = mutableMapOf<AppServerRuntimeScope, LifecycleLease>()
    private val awaitingEnd = mutableMapOf<AppServerRuntimeScope, LifecycleLease>()
    private val syncing = mutableMapOf<AppServerRuntimeScope, CompletableDeferred<Unit>>()
    private val retry = mutableSetOf<AppServerRuntimeScope>()
    private var disconnected = false
    private var failedGeneration = Long.MIN_VALUE
    private var generation: Long? = null
    var requestSync: (suspend (AppServerRuntimeScope) -> Unit)? = null
    val refresh: suspend (AppServerRuntimeScope) -> Boolean = { key ->
        lock.withLock {
            if (key !in retry) sync(key)
            key in syncing
        }
    }
    internal var delivery = TurnFanoutDelivery(viewersFor = { emptySet() })

    fun connect(source: AppServerController) {
        requestSync = { check(source.sync(it).success) }
        scope.launch {
            source.state.collect { status ->
                lock.withLock {
                    if (status == AppServerControllerState.Connected) {
                        disconnected = false
                        refreshFollowed()
                    } else resetDisconnected((status as? AppServerControllerState.Disconnected)?.failedGeneration)
                }
            }
        }
    }

    var owner: suspend (ConversationId) -> String? = { null }

    suspend fun register(conversation: ConversationId, viewer: ViewerHandle, install: suspend () -> Boolean?): Boolean? {
        val agent = owner(conversation)
        return lock.withLock {
            val joined = install()
            if (joined == true && !replay(conversation, viewer, agent)) {
                // A null agent_id is an invalidation, never an upstream request or a guessed owner.
                send(viewer, AppServerRuntimeScope(AppServerRuntimeScope.AGENT_FREE, conversation.value), UNKNOWN)
                scope.launch {
                    yield()
                    val resolved = owner(conversation) ?: return@launch
                    val key = AppServerRuntimeScope(resolved, conversation.value)
                    lock.withLock { if (state.getOrPut(key) { UNKNOWN } == UNKNOWN) sync(key) }
                }
            }
            joined
        }
    }

    private suspend fun replay(conversation: ConversationId, viewer: ViewerHandle, agent: String?): Boolean {
        val key = agent?.let { AppServerRuntimeScope(it, conversation.value) }
            ?: state.keys.singleOrNull { it.conversationId == conversation.value } ?: return false
        if (key !in state && heldAway(key)) {
            openHolders(key).forEach { remote.start(key, it) }
            state[key] = remote.active(key)?.running() ?: IDLE
        }
        val fields = state.getOrPut(key) { UNKNOWN }
        send(viewer, key, fields)
        if (fields == UNKNOWN) sync(key)
        return true
    }

    suspend fun apply(
        key: AppServerRuntimeScope,
        received: AppServerReceivedFrame,
        target: TurnFanoutDelivery,
        accepted: (AppServerTurnId?) -> Unit = {},
    ): Boolean = lock.withLock {
        if (!advance(received.connectionGeneration)) return@withLock false
        delivery = target
        if (heldAway(key)) return@withLock !received.frame.isLifecycle()
        val frame = received.frame
        if (frame !is AppServerInboundFrame.UpdateLoopStatus && retry.remove(key)) sync(key)
        // Insert journal events into the very same FIFO as the viewer lifecycle. Capture
        // the lease here: a later status can already be current when the relay consumes it.
        val active = frame.captureInputs(key, initiators)
        val process: suspend () -> Unit = {
            if (received.processLifecycle(key, active, ::status, ::finish)) accepted(knownTurn(key))
        }
        tails.blockerOf(key, holders, frame) { knownTurn(key) }?.let { blocked ->
            tails.appendHeld(key, holders, blocked to process)
            return@withLock false
        }
        process()
        !frame.isLifecycle()
    }

    private val lease: (AppServerRuntimeScope) -> LifecycleLease? = { leases[it] ?: awaitingEnd[it] }
    private val knownTurn: (AppServerRuntimeScope) -> AppServerTurnId? = { lease(it)?.first }
    private val recipients: (AppServerRuntimeScope) -> Set<ViewerHandle> = { key ->
        lease(key).liveRecipients { initiators(key) }
    }

    /** Every collector owns one release; disconnect retires all outstanding tokens. */
    suspend fun hold(runtime: AppServerRuntimeScope, input: MessageId? = null): suspend () -> Unit {
        val key = runtime.copy(actingUserId = null)
        return lock.holdLifecycle(key, holders, tails) { lifecycleHolder(knownTurn(key), input) }
    }

    private suspend fun advance(next: Long?): Boolean {
        if (next == null) return !disconnected
        val previous = generation
        if (!next.followsGeneration(previous, failedGeneration)) return false
        disconnected = false
        generation = next
        if (advancesWithoutDisconnect(reconnecting, previous, next)) reset(true)
        reconnecting = false
        return true
    }

    private var reconnecting = false
    suspend fun disconnected() = lock.withLock { resetDisconnected(generation) }

    private suspend fun resetDisconnected(failed: Long?) {
        if (failed != null) failedGeneration = maxOf(failedGeneration, failed)
        if (failed == null || (generation ?: failed) <= failed) reset(false)
    }

    private suspend fun reset(refresh: Boolean) {
        // Drain accepted work before invalidating the state it published.
        disconnected = true
        wave.cancel()
        holders.keys.toList().forEach { tails.drainHeld(it, holders) }
        disconnected = !refresh
        reconnecting = !refresh
        wave = SupervisorJob(scope.coroutineContext[Job])
        leases.clear()
        awaitingEnd.clear()
        syncing.values.forEach { it.cancel() }
        syncing.clear()
        retry.clear()
        state.keys.filterNot { heldAway(it) }.forEach { publish(it, UNKNOWN) }
        if (refresh) refreshFollowed()
    }

    private val refreshFollowed: suspend () -> Unit = {
        for (key in state.keys + journals) {
            if (key in journals || delivery.viewersFor(key.conversationId).isNotEmpty()) sync(key)
        }
    }

    private suspend fun status(
        key: AppServerRuntimeScope,
        frame: AppServerInboundFrame.UpdateLoopStatus,
        raw: JsonObject,
        active: List<NodeTurn>,
    ): Boolean {
        val loop = frame.loopStatus
        val fields = JsonObject(raw.filterKeys { it == "loop_status" })
        if (loop.status == "WAITING_ON_INPUT" || !loop.turnId?.value.isNullOrBlank()) {
            loop.leaseId(knownTurn(key))?.let { id ->
                leases[key] = id.bindInitiators(lease(key), active, frame)
                awaitingEnd.remove(key)
            }
            retry.remove(key)
            val answer = syncing.remove(key)
            answer?.complete(Unit)
            if (answer != null && loop.status == "WAITING_ON_INPUT") {
                leases.remove(key)?.let { awaitingEnd[key] = it }
            }
            publish(key, fields)
        } else invalidate(key)
        return true
    }

    private suspend fun finish(
        key: AppServerRuntimeScope,
        frame: AppServerInboundFrame.TurnFinished,
        raw: JsonObject,
        active: List<NodeTurn>,
    ): Boolean {
        if (frame.turnId == null || knownTurn(key) != frame.turnId) {
            if (!state[key].isIdle()) questionEnd(key, anonymous = frame.turnId == null)
            return false
        }
        syncing.remove(key)?.complete(Unit)
        retry.remove(key)
        val wasUnknown = state[key] == UNKNOWN
        leases[key] = requireNotNull(frame.turnId).bindInitiators(lease(key), active, frame)
        publish(key, JsonObject(raw.filterKeys { it in TERMINAL_FIELDS }))
        leases.remove(key)
        awaitingEnd.remove(key)
        if (wasUnknown) publish(key, IDLE) else state[key] = IDLE
        return true
    }

    /** An end that does not match the known turn: only one without an id makes the state unknown. */
    private suspend fun questionEnd(key: AppServerRuntimeScope, anonymous: Boolean) {
        if (anonymous && state[key] != UNKNOWN) publish(key, UNKNOWN)
        if (anonymous || knownTurn(key) == null) sync(key)
    }

    private val invalidate: suspend (AppServerRuntimeScope) -> Unit = { key ->
        leases.remove(key)
        awaitingEnd.remove(key)
        if (state[key] != UNKNOWN) publish(key, UNKNOWN)
        sync(key)
    }

    private suspend fun sync(key: AppServerRuntimeScope) {
        val source = requestSync ?: return
        if (key in syncing || disconnected) return
        if (heldAway(key)) return
        val answer = CompletableDeferred<Unit>()
        syncing[key] = answer
        scope.launch(wave) {
            yield()
            // The ack is not a snapshot. Bound both waits; retry only when another event arrives.
            runCatching {
                permits.withPermit {
                    if (!answer.isCompleted) withTimeoutOrNull(30.seconds) { source(key); answer.await() }
                }
            }
            lock.withLock {
                if (syncing[key] === answer) {
                    syncing.remove(key)
                    retry.add(key)
                    if (state[key] != UNKNOWN) publish(key, UNKNOWN)
                }
            }
        }
    }

    private val send = { viewer: ViewerHandle, key: AppServerRuntimeScope, fields: JsonObject ->
        writes.lifecycleFrame(viewer, key, fields, delivery.takeUnless { viewer in recipients(key) })
    }

    private suspend fun publish(key: AppServerRuntimeScope, fields: JsonObject) {
        state[key] = fields
        // Superseding a peer removes its subscriptions, not its in-flight input. Snapshot
        // the actual handles once; the ordered queue owns the write beyond collector exit.
        val viewers = delivery.viewersFor(key.conversationId)
        val owners = recipients(key)
        owners.forEach { writes.lifecycleFrame(it, key, fields, null) }
        (viewers - owners).forEach { writes.lifecycleFrame(it, key, fields, delivery) }
    }
}

private fun advancesWithoutDisconnect(reconnecting: Boolean, previous: Long?, next: Long): Boolean =
    !reconnecting && previous != null && next > previous
