package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.controller.AppServerControllerState
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Only lifecycle writer. The mutex covers selection and enqueue, never network I/O. */
internal class HostLifecycle(private val scope: CoroutineScope, private val writes: ObserverWriteQueue) {
    private val lock = Mutex()
    private val state = mutableMapOf<AppServerRuntimeScope, JsonObject>()
    private val sequence = mutableMapOf<AppServerRuntimeScope, Long>()
    private val tails = mutableMapOf<AppServerRuntimeScope, MutableList<AppServerReceivedFrame>>()
    private val leases = java.util.concurrent.ConcurrentHashMap<AppServerRuntimeScope, String>()
    val activeLease: (AppServerRuntimeScope) -> String? = { leases[it] }
    private val syncing = mutableMapOf<AppServerRuntimeScope, CompletableDeferred<Unit>>()
    private val retry = mutableSetOf<AppServerRuntimeScope>()
    private var disconnected = false
    private var generation: Long? = null
    var requestSync: (suspend (AppServerRuntimeScope) -> Unit)? = null
    val refresh: suspend (AppServerRuntimeScope) -> Boolean = { key ->
        lock.withLock {
            if (key !in retry) sync(key)
            key in syncing
        }
    }
    private var delivery: TurnFanoutDelivery? = null

    fun connect(source: AppServerController) {
        requestSync = { check(source.sync(it).success) }
        scope.launch {
            source.state.collect { status ->
                lock.withLock {
                    if (status == AppServerControllerState.Connected) {
                        disconnected = false
                        state.keys.forEach(::sync)
                    } else reset(false)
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
                enqueue(viewer, AppServerRuntimeScope(AppServerRuntimeScope.AGENT_FREE, conversation.value), UNKNOWN)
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

    private fun replay(conversation: ConversationId, viewer: ViewerHandle, agent: String?): Boolean {
        val key = agent?.let { AppServerRuntimeScope(it, conversation.value) }
            ?: state.keys.singleOrNull { it.conversationId == conversation.value } ?: return false
        val fields = state.getOrPut(key) { UNKNOWN }
        enqueue(viewer, key, fields)
        if (fields == UNKNOWN) sync(key)
        return true
    }

    suspend fun apply(key: AppServerRuntimeScope, received: AppServerReceivedFrame, target: TurnFanoutDelivery): Boolean = lock.withLock {
        delivery = target
        if (!advance(received.connectionGeneration)) return@withLock false
        val frame = received.frame
        if (frame !is AppServerInboundFrame.UpdateLoopStatus && retry.remove(key)) sync(key)
        val tail = tails[key]?.takeUnless { key in syncing }
        if (tail != null && frame.belongsToTail(leases[key])) {
            tail.add(received)
            return@withLock false
        }
        when (frame) {
            is AppServerInboundFrame.UpdateLoopStatus -> status(key, frame, received.raw)
            is AppServerInboundFrame.TurnFinished -> finish(key, frame, received.raw)
            else -> true
        }
    }

    /** Hold the raw tail until the engine has enqueued the last delta. A superseded owner cannot release a later tail. */
    suspend fun hold(runtime: AppServerRuntimeScope): suspend () -> Unit {
        val key = runtime.copy(actingUserId = null)
        val tail = mutableListOf<AppServerReceivedFrame>()
        lock.withLock { tails.putIfAbsent(key, tail) }
        return {
            lock.withLock {
                if (tails[key] === tail) {
                    tails.remove(key)
                    for (item in tail.sortedBy { it.raw["event_seq"].toString().toLongOrNull() }) {
                        when (val frame = item.frame) {
                            is AppServerInboundFrame.UpdateLoopStatus -> status(key, frame, item.raw)
                            is AppServerInboundFrame.TurnFinished -> finish(key, frame, item.raw)
                            else -> Unit
                        }
                    }
                }
            }
        }
    }

    private suspend fun advance(next: Long?): Boolean {
        if (next == null) return !disconnected
        val previous = generation
        if (disconnected && next == previous) return false
        if (previous != null && next < previous) return false
        disconnected = false
        generation = next
        if (previous != null && next > previous) reset(true)
        return true
    }

    suspend fun disconnected() = lock.withLock { reset(false) }

    private suspend fun reset(refresh: Boolean) {
        disconnected = !refresh
        sequence.clear()
        leases.clear()
        tails.clear()
        syncing.values.forEach { it.cancel() }
        syncing.clear()
        retry.clear()
        state.keys.forEach { key ->
            publish(key, UNKNOWN)
            if (refresh) sync(key)
        }
    }

    private suspend fun status(key: AppServerRuntimeScope, frame: AppServerInboundFrame.UpdateLoopStatus, raw: JsonObject): Boolean {
        if (!sequence.accept(key, frame.eventSeq)) return false
        val loop = frame.loopStatus
        val fields = JsonObject(raw.filterKeys { it == "loop_status" })
        if (loop.status == "WAITING_ON_INPUT" || !loop.turnId?.value.isNullOrBlank()) {
            loop.turnId?.value?.let { leases[key] = it }
            retry.remove(key)
            val requested = syncing.remove(key)
            requested?.complete(Unit)
            if (requested != null && loop.status == "WAITING_ON_INPUT") leases.remove(key)
            publish(key, fields)
        } else invalidate(key)
        return true
    }

    private suspend fun finish(key: AppServerRuntimeScope, frame: AppServerInboundFrame.TurnFinished, raw: JsonObject): Boolean {
        // sync can replay old durable terminals before its uncorrelated status snapshot.
        if (key in syncing || !sequence.accept(key, frame.eventSeq)) return false
        if (frame.turnId == null || leases[key] != frame.turnId.value) {
            invalidate(key)
            return false
        }
        leases.remove(key)
        publish(key, JsonObject(raw.filterKeys { it in TERMINAL_FIELDS }))
        state[key] = IDLE
        return true
    }


    private suspend fun invalidate(key: AppServerRuntimeScope) {
        if (state[key] != UNKNOWN) publish(key, UNKNOWN)
        sync(key)
    }

    private fun sync(key: AppServerRuntimeScope) {
        val source = requestSync ?: return
        if (key in syncing || disconnected) return
        val answer = CompletableDeferred<Unit>()
        syncing[key] = answer
        scope.launch {
            yield()
            // The ack is not a snapshot. Bound both waits; retry only when another event arrives.
            runCatching { withTimeoutOrNull(30.seconds) { source(key); answer.await() } }
            lock.withLock {
                if (syncing[key] === answer) {
                    syncing.remove(key)
                    retry.add(key)
                    if (state[key] != UNKNOWN) publish(key, UNKNOWN)
                }
            }
        }
    }

    private suspend fun publish(key: AppServerRuntimeScope, fields: JsonObject) {
        state[key] = fields
        delivery?.viewersFor?.invoke(key.conversationId)?.forEach { enqueue(it, key, fields) }
    }

    private fun enqueue(viewer: ViewerHandle, key: AppServerRuntimeScope, fields: JsonObject) {
        val type = if ("loop_status" in fields) "update_loop_status" else "turn_finished"
        writes.enqueue(viewer) {
            yield()
            if (viewer is IrohViewerHandle) viewer.writeProtocolFrame(type, key, fields)
            else viewer.writeFrame(protocolFrame(type, key, fields, null).toString())
        }
    }
}

private val TERMINAL_FIELDS = setOf("turn_id", "run_id", "stop_reason", "error", "usage")
private fun snapshot(status: String) = buildJsonObject { put("loop_status", buildJsonObject { put("status", status) }) }
private val UNKNOWN = snapshot("UNKNOWN")
private val IDLE = snapshot("WAITING_ON_INPUT")

private fun MutableMap<AppServerRuntimeScope, Long>.accept(key: AppServerRuntimeScope, seq: Long): Boolean {
    if (seq <= (this[key] ?: Long.MIN_VALUE)) return false
    this[key] = seq
    return true
}

private fun AppServerInboundFrame.belongsToTail(lease: String?): Boolean = when (this) {
    is AppServerInboundFrame.TurnFinished -> lease != null && turnId?.value == lease
    is AppServerInboundFrame.UpdateLoopStatus -> loopStatus.status == "WAITING_ON_INPUT"
    else -> false
}
