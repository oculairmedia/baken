package ca.oculair.baken.data.teleport

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** The device and connection name are one provenance record for the continued turn. */
internal data class TeleportSource(val deviceId: String, val connectionName: String)

/** The owning App Server socket serializes these commands in its normal control queue. */
internal fun interface TeleportWriter {
    suspend fun enqueueTeleport(encode: () -> String?)
}

/**
 * Protocol for one trusted, generation-local runtime. The host owns the gate, process selection,
 * idempotency and outcomes. This adapter never redials, changes slots or retries a command.
 */
internal class TeleportRuntime(
    private val controls: Flow<JsonObject>,
    private val writer: TeleportWriter,
    private val current: () -> Boolean,
    private val nextId: () -> String,
    private val timeout: Duration,
) {
    init {
        require(timeout.isPositive() && timeout.isFinite())
    }

    /** Drain the source. The ready event is keyed by runtime and teleport id, without a request id. */
    suspend fun request(command: TeleportRequest): TeleportReady {
        command.key.requireNamedScope()
        val frame = command.copy(requestId = nextId()).encoded()
        val answer = withTimeoutOrNull(timeout) {
            exchange(frame) { it.matches("teleport_ready", command.runtime, command.teleportId) }
        }
        if (answer == null) {
            val reason = "quiesce_timeout"
            fail(TeleportFailed(teleportId = command.teleportId, runtime = command.runtime, error = reason))
            return TeleportReady(JsonObject(emptyMap()), command.teleportId, command.runtime, false, false, error = reason)
        }
        return TeleportWire.json.decodeFromJsonElement(TeleportReady.serializer(), answer)
    }

    /** A failure without a request id has no acknowledgement on the wire. */
    suspend fun fail(command: TeleportFailed): TeleportFailedAck? = withTimeout(timeout) {
        command.key.requireNamedScope()
        val frame = command.encoded()
        if (command.requestId == null) {
            enqueue(frame)
            return@withTimeout null
        }
        val ack = exchange(frame) {
            it.matches("teleport_failed_ack", command.runtime, command.teleportId) &&
                it["request_id"] == JsonPrimitive(command.requestId) && it["accepted"] == JsonPrimitive(true)
        }
        TeleportWire.json.decodeFromJsonElement(TeleportFailedAck.serializer(), ack)
    }

    /**
     * Pre-arm a different process. On admission return the exact payload for the outcome ledger.
     * A runtime refusal or withdrawn permission before the input is sent returns null.
     * A lost acknowledgement throws: the target may already be running the continuation.
     */
    suspend fun continueOnTarget(
        request: TeleportRequest,
        ready: TeleportReady,
        source: TeleportSource,
        admit: () -> Boolean = { true },
    ): String? = withTimeout(minOf(timeout, 60.seconds)) {
        request.key.requireNamedScope()
        require(ready.success && source.deviceId.isNotBlank() && source.connectionName.isNotBlank())
        require(ready.runtime == request.runtime && ready.teleportId == request.teleportId)
        ready.continuation?.requireValidContinuation()
        val start = ready.preArm(nextId())
        val response = exchange(start) {
            it.responseTo(start, "runtime_start_response", ready) &&
                (it.matchesScope(ready.runtime) || (it["success"] == JsonPrimitive(false) && "runtime" !in it))
        }
        // A client can still abort while runtime_start is in flight. The input is the point of no return.
        if (!response.confirmed("success") || !admit()) return@withTimeout null
        val input = ready.continueInput(nextId(), source)
        val receipt = exchange(input) {
            it.responseTo(input, "input_accepted", ready) && it.matchesScope(ready.runtime)
        }
        if (receipt.confirmed("accepted")) input.getValue("payload").toString() else null
    }

    private suspend fun exchange(command: JsonObject, matches: (JsonObject) -> Boolean): JsonObject = coroutineScope {
        // The local App Server may reply before enqueue returns, including an idle source.
        val reply = async(start = CoroutineStart.UNDISPATCHED) { controls.first { matches(it) } }
        enqueue(command)
        reply.await().also { check(current()) { "Teleport runtime generation ended" } }
    }

    private suspend fun enqueue(frame: JsonObject) {
        val context = currentCoroutineContext()
        context.ensureActive()
        check(current()) { "Teleport runtime generation ended" }
        val job = context.job
        writer.enqueueTeleport { if (job.isCancelled || !current()) null else frame.toString() }
    }
}

// Validate the same fields as the durable ledger before the target can start a turn.
private fun JsonObject.requireValidContinuation() {
    val approvals = this["approvals"]
    require(approvals is JsonArray && approvals.all { it is JsonObject })
    val consumers = this["terminal_consumer_ids"] ?: return
    require(consumers is JsonArray && consumers.all { it is JsonPrimitive && it.isString })
}

private fun TeleportKey.requireNamedScope() {
    require(agentId.isNotBlank() && conversationId.isNotBlank() && teleportId.isNotBlank())
}

private fun TeleportCommand.encoded(): JsonObject =
    TeleportWire.json.encodeToJsonElement(TeleportCommand.serializer(), this).jsonObject

private fun JsonObject.matches(type: String, scope: TeleportRuntimeScope, id: String): Boolean =
    this["type"] == JsonPrimitive(type) && this["teleport_id"] == JsonPrimitive(id) && matchesScope(scope)

private fun JsonObject.matchesScope(scope: TeleportRuntimeScope): Boolean {
    val runtime = this["runtime"] as? JsonObject ?: return false
    return runtime["agent_id"] == JsonPrimitive(scope.agentId) &&
        runtime["conversation_id"] == JsonPrimitive(scope.conversationId) &&
        runtime["acting_user_id"] == scope.actingUserId?.let { JsonPrimitive(it) }
}

private fun JsonObject.responseTo(command: JsonObject, type: String, ready: TeleportReady): Boolean =
    this["type"] == JsonPrimitive(type) && this["request_id"] == command["request_id"] &&
        ("teleport_id" !in this || this["teleport_id"] == JsonPrimitive(ready.teleportId))

private fun JsonObject.confirmed(field: String): Boolean = when (this[field]) {
    JsonPrimitive(true) -> true
    JsonPrimitive(false) -> false
    else -> error("Invalid teleport response")
}

private fun TeleportReady.preArm(id: String): JsonObject = buildJsonObject {
    put("type", "runtime_start")
    put("request_id", id)
    put("agent_id", runtime.agentId)
    put("conversation_id", runtime.conversationId)
    put("teleport_id", teleportId)
    mode?.let { put("mode", it) }
}

private fun TeleportReady.continueInput(id: String, source: TeleportSource): JsonObject = buildJsonObject {
    put("type", "input")
    put("request_id", id)
    put("runtime", TeleportWire.json.encodeToJsonElement(TeleportRuntimeScope.serializer(), runtime))
    put("payload", buildJsonObject {
        put("kind", "teleport_continue")
        put("client_preferences", clientPreferences)
        put("teleport_id", teleportId)
        put("source", buildJsonObject {
            put("device_id", source.deviceId)
            put("connection_name", source.connectionName)
        })
        continuation?.let { put("continuation", it) }
    })
}
