package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.yield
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

internal fun AppServerInboundFrame.belongsToTail(lease: String?): Boolean = when (this) {
    is AppServerInboundFrame.TurnFinished -> lease != null && turnId?.value == lease
    is AppServerInboundFrame.UpdateLoopStatus -> loopStatus.status == "WAITING_ON_INPUT"
    else -> false
}

internal fun ObserverWriteQueue.lifecycleFrame(viewer: ViewerHandle, key: AppServerRuntimeScope, fields: JsonObject) {
    val type = if ("loop_status" in fields) "update_loop_status" else "turn_finished"
    enqueue(viewer) {
        yield()
        if (viewer is IrohViewerHandle) viewer.writeProtocolFrame(type, key, fields)
        else viewer.writeFrame(protocolFrame(type, key, fields, null).toString())
    }
}

internal fun Long.followsGeneration(previous: Long?, disconnected: Boolean): Boolean =
    previous == null || this > previous || (this == previous && !disconnected)

internal suspend fun MutableList<suspend () -> Unit>?.dispatchLifecycle(wait: Boolean, apply: suspend () -> Unit) {
    if (this == null || (isEmpty() && !wait)) apply() else add(apply)
}

internal suspend fun AppServerReceivedFrame.processLifecycle(
    key: AppServerRuntimeScope,
    status: suspend (AppServerRuntimeScope, AppServerInboundFrame.UpdateLoopStatus, JsonObject) -> Boolean,
    finish: suspend (AppServerRuntimeScope, AppServerInboundFrame.TurnFinished, JsonObject) -> Boolean,
): Boolean = when (val event = frame) {
    is AppServerInboundFrame.UpdateLoopStatus -> status(key, event, raw)
    is AppServerInboundFrame.TurnFinished -> finish(key, event, raw)
    else -> false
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
            if (remaining > 0) holders[key] = remaining else {
                holders.remove(key)
                tails.remove(key)
                tail.forEach { it() }
            }
        }
    }
}
