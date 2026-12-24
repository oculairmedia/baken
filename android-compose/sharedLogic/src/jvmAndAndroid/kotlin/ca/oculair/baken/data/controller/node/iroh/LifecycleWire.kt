package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.yield
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val TERMINAL_FIELDS = setOf("turn_id", "run_id", "stop_reason", "error", "usage")
private fun snapshot(status: String) = buildJsonObject { put("loop_status", buildJsonObject { put("status", status) }) }
internal val UNKNOWN = snapshot("UNKNOWN")
internal val IDLE = snapshot("WAITING_ON_INPUT")

internal fun AppServerInboundFrame.isLifecycle() =
    this is AppServerInboundFrame.UpdateLoopStatus || this is AppServerInboundFrame.TurnFinished

/** Per-collector predicate, also observing status evidence that the input joined its predecessor. */
internal typealias LifecycleHolder = (AppServerInboundFrame, AppServerTurnId?) -> Boolean

/** A lease already running before input submission belongs to the predecessor. */
internal fun lifecycleHolder(predecessor: AppServerTurnId?, input: MessageId?): LifecycleHolder {
    var excluded = predecessor
    return { frame, lease ->
        val status = (frame as? AppServerInboundFrame.UpdateLoopStatus)?.loopStatus
        if (input != null && status?.clientMessageIdsByRunId?.values.orEmpty().any { input.value in it }) {
            excluded = null
        }
        lease == null || excluded != lease
    }
}

/** Start a FIFO only for an eligible collector; never overtake an existing FIFO. */
internal fun AppServerInboundFrame.waitsForDrain(
    tail: List<*>?,
    lease: AppServerTurnId?,
    holders: Set<LifecycleHolder>,
): Boolean {
    if (!tail.isNullOrEmpty()) return true
    val eligible = holders.map { it(this, lease) }.any { it }
    return eligible && belongsToTail(lease)
}

private fun AppServerInboundFrame.belongsToTail(lease: AppServerTurnId?): Boolean = when (this) {
    is AppServerInboundFrame.TurnFinished -> lease != null && turnId == lease
    is AppServerInboundFrame.UpdateLoopStatus -> loopStatus.status == "WAITING_ON_INPUT"
    else -> false
}

/** A null policy keeps the initiator's unbounded delivery contract. */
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

internal fun Long.followsGeneration(previous: Long?, disconnected: Boolean): Boolean =
    previous == null || this > previous || (this == previous && !disconnected)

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
    tails: MutableMap<AppServerRuntimeScope, MutableList<suspend () -> Unit>>,
    create: () -> LifecycleHolder,
): suspend () -> Unit {
    val holder = withLock {
        create().also { holders.getOrPut(key) { mutableSetOf() }.add(it) }
    }
    return {
        withLock {
            val active = holders[key] ?: return@withLock
            if (active.remove(holder) && active.isEmpty()) tails.drainHeld(key, holders)
        }
    }
}

// Enough for a burst of tail frames plus the start of a queued reply. At this point
// prefer early delivery over retaining another reply behind a stuck collector.
private const val MAX_HELD_FRAMES = 128

internal suspend fun MutableMap<AppServerRuntimeScope, MutableList<suspend () -> Unit>>.appendHeld(
    key: AppServerRuntimeScope,
    holders: MutableMap<AppServerRuntimeScope, MutableSet<LifecycleHolder>>,
    process: suspend () -> Unit,
) {
    val tail = getOrPut(key) { mutableListOf() }
    tail.add(process)
    if (tail.size < MAX_HELD_FRAMES) return
    Telemetry.event(
        "IrohNode", "turn.hold_limit",
        "agentId" attr key.agentId, "conversationId" attr key.conversationId, "count" attr tail.size,
        level = Telemetry.Level.WARN,
    )
    drainHeld(key, holders)
}

internal suspend fun MutableMap<AppServerRuntimeScope, MutableList<suspend () -> Unit>>.drainHeld(
    key: AppServerRuntimeScope,
    holders: MutableMap<AppServerRuntimeScope, MutableSet<LifecycleHolder>>,
) {
    holders.remove(key)
    val tail = remove(key) ?: return
    tail.forEach { it() }
    tail.clear() // Outstanding release tokens still reference the detached list.
}
