package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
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

internal fun AppServerInboundFrame.waitsForDrain(tail: List<*>?, lease: AppServerTurnId?): Boolean =
    tail != null && (tail.isNotEmpty() || belongsToTail(lease))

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
    runtime: AppServerRuntimeScope,
    holders: MutableMap<AppServerRuntimeScope, Int>,
    tails: MutableMap<AppServerRuntimeScope, MutableList<suspend () -> Unit>>,
): suspend () -> Unit {
    val key = runtime.copy(actingUserId = null)
    val tail = withLock {
        holders[key] = (holders[key] ?: 0) + 1
        tails.getOrPut(key) { mutableListOf() }
    }
    var released = false
    return {
        withLock {
            if (released || tails[key] !== tail) return@withLock
            released = true
            val remaining = holders.getValue(key) - 1
            if (remaining > 0) holders[key] = remaining else tails.drainHeld(key, holders)
        }
    }
}

// Enough for a burst of tail frames plus the start of a queued reply. At this point
// prefer early delivery over retaining another reply behind a stuck collector.
private const val MAX_HELD_FRAMES = 128

internal suspend fun MutableMap<AppServerRuntimeScope, MutableList<suspend () -> Unit>>.appendHeld(
    key: AppServerRuntimeScope,
    holders: MutableMap<AppServerRuntimeScope, Int>,
    process: suspend () -> Unit,
) {
    val tail = getValue(key)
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
    holders: MutableMap<AppServerRuntimeScope, Int>,
) {
    holders.remove(key)
    val tail = remove(key) ?: return
    tail.forEach { it() }
    tail.clear() // Outstanding release tokens still reference the detached list.
}
