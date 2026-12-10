package com.letta.mobile.data.teleport

import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * letta-code's `teleport_*` frames, verbatim (docs/reference/contracts/teleport-v1, `upstream/teleport-protocol.d.ts`).
 * Names and shapes are upstream's; readers tolerate unknown fields. The continuation and the client preferences stay
 * raw JSON, as `AppServerInputPayload.TeleportContinue` keeps its continuation: a node relays them and never rewrites
 * them, and a typed copy would drop what a newer runtime adds.
 *
 * These are the one Kotlin model of the frames. They live here, not beside the App Server client's frames, because that
 * package is at its type cap and importing it from here would close a package cycle through the node; the App Server
 * client may import this package instead.
 */
internal object TeleportWire {
    /** The control-frame `type`s of [TeleportCommand]. */
    val COMMAND_TYPES: Set<String> = setOf("teleport_probe", "teleport_request", "teleport_failed")

    /** The node protocol's frame JSON: unknown fields tolerated, absent optionals omitted, `type` as discriminator. */
    val json: Json = LettaJson.wire

    /** One client frame whose `type` is in [COMMAND_TYPES]; throws on a frame that does not fit its declaration. */
    fun decodeCommand(frame: String): TeleportCommand = json.decodeFromString(TeleportCommand.serializer(), frame)

    /** The frame the node writes for [message], `type` included (telemetry logs that, not a class name R8 renames). */
    fun encodeFrame(message: TeleportMessage): JsonObject =
        json.encodeToJsonElement(TeleportMessage.serializer(), message).jsonObject

    /** [encodeFrame] as the text the node writes. */
    fun encode(message: TeleportMessage): String = encodeFrame(message).toString()
}

/**
 * Upstream's `RuntimeScope<string>` (`runtime-scope.d.ts`, its `AgentRuntimeScope`): the agent and conversation a
 * teleport frame addresses. The agent is required, unlike the App Server client's runtime scope, which models
 * `ConversationRuntimeScope` and admits agent-free conversations (contract T-5).
 */
@Serializable
internal data class TeleportRuntimeScope(
    @SerialName("agent_id") val agentId: String,
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("acting_user_id") val actingUserId: String? = null,
)

/** One teleport (contract W-5): the agent, the conversation and the teleport id; the acting user is not part of it. */
internal data class TeleportKey(val agentId: String, val conversationId: String, val teleportId: String) {
    constructor(runtime: TeleportRuntimeScope, teleportId: String) : this(runtime.agentId, runtime.conversationId, teleportId)
}

/** `TeleportRequestCommand.target`: [deviceId] is the target node's identity; [connectionId] is only a route hint. */
@Serializable
internal data class TeleportTarget(
    @SerialName("connection_id") val connectionId: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("connection_name") val connectionName: String,
)

/** `TeleportProtocolCommand`: what a client sends to the node that holds the conversation. */
@Serializable
internal sealed interface TeleportCommand {
    /** The conversation the command addresses. */
    val runtime: TeleportRuntimeScope
}

/** `TeleportProbeCommand`: can this node teleport [runtime] out now, and with which guarantees. */
@Serializable
@SerialName("teleport_probe")
internal data class TeleportProbe(
    @SerialName("request_id") val requestId: String,
    override val runtime: TeleportRuntimeScope,
) : TeleportCommand

/** `TeleportRequestCommand`: teleport [runtime] to [target]. */
@Serializable
@SerialName("teleport_request")
internal data class TeleportRequest(
    @SerialName("request_id") val requestId: String,
    @SerialName("teleport_id") val teleportId: String,
    override val runtime: TeleportRuntimeScope,
    val target: TeleportTarget,
) : TeleportCommand {
    /** The teleport this request names. */
    val key: TeleportKey get() = TeleportKey(runtime, teleportId)
}

/** `TeleportFailedCommand`: the teleport [teleportId] cannot finish; the source resumes the conversation. */
@Serializable
@SerialName("teleport_failed")
internal data class TeleportFailed(
    @SerialName("request_id") val requestId: String? = null,
    @SerialName("teleport_id") val teleportId: String,
    override val runtime: TeleportRuntimeScope,
    val error: String,
) : TeleportCommand {
    /** The teleport this failure names. */
    val key: TeleportKey get() = TeleportKey(runtime, teleportId)
}

/** `TeleportProtocolMessage`: what the node answers. */
@Serializable
internal sealed interface TeleportMessage

/** `TeleportProbeResponseMessage`; every flag is `false` unless this node gives it for [runtime] now. */
@Serializable
@SerialName("teleport_probe_response")
internal data class TeleportProbeResponse(
    @SerialName("request_id") val requestId: String,
    val runtime: TeleportRuntimeScope,
    val supported: Boolean,
    @SerialName("drains_accepted_inputs") val drainsAcceptedInputs: Boolean,
    @SerialName("idempotent_continuation") val idempotentContinuation: Boolean,
    @SerialName("transfers_terminal_consumers") val transfersTerminalConsumers: Boolean,
) : TeleportMessage

/**
 * `TeleportReadyMessage`: the outcome of one teleport, [success] or not. [clientPreferences] (`ClientPreferences`) and
 * [continuation] (`TeleportContinuation`) are relayed verbatim; [mode] is upstream's permission mode name.
 */
@Serializable
@SerialName("teleport_ready")
internal data class TeleportReady(
    @SerialName("client_preferences") val clientPreferences: JsonObject,
    @SerialName("teleport_id") val teleportId: String,
    val runtime: TeleportRuntimeScope,
    val success: Boolean,
    @SerialName("active_turn") val activeTurn: Boolean,
    val mode: String? = null,
    val continuation: JsonObject? = null,
    val error: String? = null,
) : TeleportMessage

/** `TeleportFailedAckMessage`: the source accepted a [TeleportFailed] that carried a request id. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("teleport_failed_ack")
internal data class TeleportFailedAck(
    @SerialName("request_id") val requestId: String,
    @SerialName("teleport_id") val teleportId: String,
    val runtime: TeleportRuntimeScope,
    /** Upstream types it as the literal `true`, so it is always written. */
    @EncodeDefault val accepted: Boolean = true,
) : TeleportMessage
