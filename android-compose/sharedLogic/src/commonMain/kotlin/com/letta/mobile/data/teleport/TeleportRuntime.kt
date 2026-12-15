package com.letta.mobile.data.teleport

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
     * Pre-arm a different process, then await admission. Only an explicit refusal returns false.
     * A lost acknowledgement throws: the target may already be running the continuation.
     */
    suspend fun continueOnTarget(
        request: TeleportRequest,
        ready: TeleportReady,
        sourceId: String,
        sourceName: String,
    ): Boolean = withTimeout(minOf(timeout, 60.seconds)) {
        request.key.requireNamedScope()
        require(ready.success && sourceId.isNotBlank() && sourceName.isNotBlank())
        require(ready.runtime == request.runtime && ready.teleportId == request.teleportId)
        require(ready.continuation == null || ready.continuation["approvals"] is JsonArray)
        val start = ready.preArm(nextId())
        val response = exchange(start) {
            it.responseTo(start, "runtime_start_response", ready) &&
                (it.matchesScope(ready.runtime) || (it["success"] == JsonPrimitive(false) && "runtime" !in it))
        }
        if (!response.confirmed("success")) return@withTimeout false
        val input = ready.continueInput(nextId(), sourceId, sourceName)
        val receipt = exchange(input) {
            it.responseTo(input, "input_accepted", ready) && it.matchesScope(ready.runtime)
        }
        receipt.confirmed("accepted")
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

private fun TeleportReady.continueInput(id: String, sourceId: String, sourceName: String): JsonObject = buildJsonObject {
    put("type", "input")
    put("request_id", id)
    put("runtime", TeleportWire.json.encodeToJsonElement(TeleportRuntimeScope.serializer(), runtime))
    put("payload", buildJsonObject {
        put("kind", "teleport_continue")
        put("client_preferences", clientPreferences)
        put("teleport_id", teleportId)
        put("source", buildJsonObject {
            put("device_id", sourceId)
            put("connection_name", sourceName)
        })
        continuation?.let { put("continuation", it) }
    })
}
