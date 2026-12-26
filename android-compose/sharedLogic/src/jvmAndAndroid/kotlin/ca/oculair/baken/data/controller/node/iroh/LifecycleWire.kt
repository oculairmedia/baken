package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import java.lang.ref.WeakReference
import kotlinx.coroutines.yield
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal val TERMINAL_FIELDS = setOf("turn_id", "run_id", "stop_reason", "error", "usage")
private fun snapshot(status: String) = buildJsonObject { put("loop_status", buildJsonObject { put("status", status) }) }
internal val UNKNOWN = snapshot("UNKNOWN")
internal val IDLE = snapshot("WAITING_ON_INPUT")

/** Whether this shown state is idle, with or without a turn id. */
internal fun JsonObject?.isIdle(): Boolean = this?.loopState() == IDLE.loopState()

private fun JsonObject.loopState() = get("loop_status")?.jsonObject?.get("status")

internal fun AppServerInboundFrame.isLifecycle() =
    this is AppServerInboundFrame.UpdateLoopStatus || this is AppServerInboundFrame.TurnFinished

/** Arrival-time input attribution and a separate, read-only ownership predicate. */
internal typealias LifecycleHolder = Pair<(AppServerInboundFrame, AppServerTurnId?) -> Unit, (AppServerTurnId) -> Boolean>

/** A lease already running before input submission belongs to the predecessor. */
internal fun lifecycleHolder(predecessor: AppServerTurnId?, input: MessageId?): LifecycleHolder {
    var excluded = predecessor
    val foreign = mutableSetOf<AppServerTurnId>()
    val note: (AppServerInboundFrame, AppServerTurnId?) -> Unit = { frame, lease ->
        when (frame) {
            is AppServerInboundFrame.TurnFinished -> when (frame.answers(input)) {
                true -> excluded = excluded.takeUnless { it == frame.turnId }
                false -> frame.turnId?.let(foreign::add)
                null -> Unit
            }
            is AppServerInboundFrame.UpdateLoopStatus ->
                if ((frame.loopStatus.turnId ?: lease) == excluded && frame.names(input)) excluded = null
            else -> Unit
        }
    }
    return note to { lease -> excluded != lease && lease !in foreign }
}

/** Whether [input] belongs to the ended turn; null when the end or the holder names no input. */
private fun AppServerInboundFrame.TurnFinished.answers(input: MessageId?): Boolean? =
    input?.takeIf { clientMessageIds.isNotEmpty() }?.let { it.value in clientMessageIds }

private fun AppServerInboundFrame.UpdateLoopStatus.names(input: MessageId?): Boolean =
    input != null && loopStatus.clientMessageIdsByRunId.values.any { input.value in it }

/** A frame's boundary check and action; only the check is run again at the front. */
internal typealias HeldLifecycleFrame = Pair<(Set<LifecycleHolder>) -> Boolean, suspend () -> Unit>

/** Only a boundary for the current turn can block the queue. */
internal fun AppServerInboundFrame.needsHolder(lease: AppServerTurnId?, holders: Set<LifecycleHolder>): Boolean =
    lease?.let { turn -> belongsToTail(turn) && holders.any { it.second(turn) } } ?: false

private fun AppServerInboundFrame.belongsToTail(lease: AppServerTurnId): Boolean = when (this) {
    is AppServerInboundFrame.TurnFinished -> turnId == lease
    is AppServerInboundFrame.UpdateLoopStatus -> loopStatus.status == "WAITING_ON_INPUT"
    else -> false
}

/** One upstream turn owns its recipients even if the engine collector finishes before this relay. */
internal typealias LifecycleLease = Pair<AppServerTurnId, List<WeakReference<ViewerHandle>>>

internal fun AppServerTurnId.bindInitiators(previous: LifecycleLease?, active: Map<ViewerHandle, NodeTurn>): LifecycleLease {
    if (previous?.first == this) return previous
    return this to active.map { (viewer, turn) ->
        turn.lifecycleAssigned = true
        (viewer as? IrohViewerHandle)?.liveWire ?: WeakReference(viewer)
    }
}

/** A queued initiator write follows the original connection, not a replacement peer registration. */
internal fun ObserverWriteQueue.lifecycleFrame(
    viewer: ViewerHandle,
    key: AppServerRuntimeScope,
    fields: JsonObject,
    observer: TurnFanoutDelivery?,
) {
    val type = if ("loop_status" in fields) "update_loop_status" else "turn_finished"
    enqueue(viewer) {
        yield()
        val write: suspend () -> Boolean = {
            if (viewer is IrohViewerHandle) viewer.writeProtocolFrame(type, key, fields)
            else viewer.writeFrame(protocolFrame(type, key, fields, null).toString())
        }
        if (observer == null) write()
        else if (withTimeoutOrNull(observer.observerWriteTimeoutMs) { write() } != true) {
            runCatching { observer.unregisterViewer(key.conversationId, viewer) }
        }
    }
}

internal fun Long.followsGeneration(previous: Long?, failed: Long): Boolean =
    this > failed && (previous == null || this >= previous)

internal suspend fun AppServerReceivedFrame.processLifecycle(
    key: AppServerRuntimeScope,
    status: suspend (AppServerRuntimeScope, AppServerInboundFrame.UpdateLoopStatus, JsonObject) -> Boolean,
    finish: suspend (AppServerRuntimeScope, AppServerInboundFrame.TurnFinished, JsonObject) -> Boolean,
): Boolean = when (val event = frame) {
    is AppServerInboundFrame.UpdateLoopStatus -> status(key, event, raw)
    is AppServerInboundFrame.TurnFinished -> finish(key, event, raw)
    else -> true
}

internal suspend fun Mutex.holdLifecycle(
    key: AppServerRuntimeScope,
    holders: MutableMap<AppServerRuntimeScope, MutableSet<LifecycleHolder>>,
    tails: MutableMap<AppServerRuntimeScope, ArrayDeque<HeldLifecycleFrame>>,
    create: () -> LifecycleHolder,
): suspend () -> Unit {
    val holder = withLock {
        create().also { holders.getOrPut(key) { mutableSetOf() }.add(it) }
    }
    return {
        withLock {
            val active = holders[key] ?: return@withLock
            if (!active.remove(holder)) return@withLock
            if (active.isEmpty()) holders.remove(key)
            tails.drainReady(key, active)
        }
    }
}

// Enough for a burst of tail frames plus the start of a queued reply. At this point
// prefer early delivery over retaining another reply behind a stuck collector.
private const val MAX_HELD_FRAMES = 128

internal suspend fun MutableMap<AppServerRuntimeScope, ArrayDeque<HeldLifecycleFrame>>.appendHeld(
    key: AppServerRuntimeScope,
    holders: MutableMap<AppServerRuntimeScope, MutableSet<LifecycleHolder>>,
    frame: HeldLifecycleFrame,
) {
    val tail = getOrPut(key) { ArrayDeque() }
    tail.addLast(frame)
    if (tail.size < MAX_HELD_FRAMES) return
    Telemetry.event(
        "IrohNode", "turn.hold_limit",
        "agentId" attr key.agentId, "conversationId" attr key.conversationId, "count" attr tail.size,
        level = Telemetry.Level.WARN,
    )
    drainHeld(key, holders)
}

/** What holds [frame] back, or null when it may run now. [turn] is read again: draining can change it. */
internal suspend fun MutableMap<AppServerRuntimeScope, ArrayDeque<HeldLifecycleFrame>>.blockerOf(
    key: AppServerRuntimeScope,
    holders: MutableMap<AppServerRuntimeScope, MutableSet<LifecycleHolder>>,
    frame: AppServerInboundFrame,
    turn: () -> AppServerTurnId?,
): ((Set<LifecycleHolder>) -> Boolean)? {
    val active = holders[key].orEmpty()
    val present = active.toSet()
    active.forEach { it.first(frame, turn()) }
    if (frame is AppServerInboundFrame.TurnFinished) drainReady(key, active)
    val blocked: (Set<LifecycleHolder>) -> Boolean = { frame.needsHolder(turn(), present.intersect(it)) }
    return blocked.takeUnless { this[key].isNullOrEmpty() && !blocked(active) }
}

internal suspend fun MutableMap<AppServerRuntimeScope, ArrayDeque<HeldLifecycleFrame>>.drainHeld(
    key: AppServerRuntimeScope,
    holders: MutableMap<AppServerRuntimeScope, MutableSet<LifecycleHolder>>,
) {
    holders.remove(key)
    val tail = remove(key) ?: return
    tail.drainReady(emptySet())
}

private suspend fun ArrayDeque<HeldLifecycleFrame>.drainReady(active: Set<LifecycleHolder>) {
    while (isNotEmpty() && !first().first(active)) removeFirst().second()
}

internal suspend fun MutableMap<AppServerRuntimeScope, ArrayDeque<HeldLifecycleFrame>>.drainReady(
    key: AppServerRuntimeScope,
    active: Set<LifecycleHolder>,
) {
    val tail = this[key] ?: return
    tail.drainReady(active)
    if (tail.isEmpty()) remove(key)
}
