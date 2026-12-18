package com.letta.mobile.data.runtime.delivery

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Only a negative host acknowledgement can authorize a delayed send. Keep just the contract fields for
 * a downstream relay. A core holder ID identifies a writer, with no binding to a shell connection.
 * [heldBy] is set only for a stable `active` placement on another core (N-4.6a "send to the holder").
 */
internal class InputPlacementRefusal(
    val fields: JsonObject,
    val retryAfterMs: Long?,
    val heldBy: ForeignHolder? = null,
)

/**
 * The core that holds the agent and the epoch it holds it in, as a P-63 refusal names them. Both are
 * core keys: never a shell address to dial. Only a session the caller already authenticated, confirmed
 * against this exact holder and epoch, may receive the input again.
 */
internal data class ForeignHolder(val node: String, val epoch: Long, val claimant: String)

/** Decode the original node-protocol-v1 N-4.6a envelope before unknown keys or malformed scalar types are lost. */
internal fun JsonObject.inputPlacementRefusal(): InputPlacementRefusal? {
    if (this["accepted"] != JsonPrimitive(false) || "disposition" in this || text("request_id") == null) return null
    val scope = this["runtime"] as? JsonObject ?: return null
    val agent = scope.scopedAgent() ?: return null
    return when {
        text("error") == "placement_unavailable" -> unavailable()
        "retry_after_ms" in this -> null
        else -> (this["placement"] as? JsonObject)?.placement(agent, text("error"))
    }
}

private fun JsonObject.scopedAgent(): String? {
    if (text("conversation_id") == null) return null
    if ("acting_user_id" in this && text("acting_user_id") == null) return null
    return text("agent_id")
}

private fun JsonObject.unavailable(): InputPlacementRefusal? {
    if ("placement" in this || this["retry_after_ms"] != retryHint) return null
    return InputPlacementRefusal(buildJsonObject { put("retry_after_ms", retryHint) }, RETRY_AFTER_MS)
}

private fun JsonObject.placement(agent: String, error: String?): InputPlacementRefusal? {
    val epoch = validEpoch() ?: return null
    val holder = text("holder_node_id")
    if (text("agent_id") != agent || error != "not_holder: agent lives on ${holder ?: "none"}") return null
    val moving = text("state") == "moving"
    if (!validHolder(holder) || !validDelay(moving)) return null
    val keys = setOf("agent_id", "holder_node_id", "state", "retry_after_ms")
    val placement = JsonObject(filterKeys { it in keys } + ("epoch" to epoch))
    val fields = buildJsonObject { put("placement", placement) }
    if (moving) return InputPlacementRefusal(fields, RETRY_AFTER_MS)
    return InputPlacementRefusal(fields, retryAfterMs = null, heldBy = holder?.let { epoch.heldBy(it) })
}

/** [validHolder] admits a holder only for `active` or `moving`, and [validEpoch] already checked both fields. */
private fun JsonObject.heldBy(node: String): ForeignHolder? {
    val n = (this["n"] as? JsonPrimitive)?.longOrNull ?: return null
    val claimant = text("claimant") ?: return null
    return ForeignHolder(node, n, claimant)
}

private fun JsonObject.validHolder(holder: String?): Boolean = when (text("state")) {
    "active", "moving" -> holder != null && nodeId.matches(holder)
    "placeless", "superseded_unknown" -> this["holder_node_id"] == JsonNull
    else -> false
}

private fun JsonObject.validDelay(moving: Boolean): Boolean =
    if (moving) this["retry_after_ms"] == retryHint else "retry_after_ms" !in this

private fun JsonObject.validEpoch(): JsonObject? {
    val epoch = this["epoch"] as? JsonObject ?: return null
    val number = epoch["n"] as? JsonPrimitive ?: return null
    val n = number.longOrNull ?: 0L
    val valid = n > 0 && number == JsonPrimitive(n) && nodeId.matches(epoch.text("claimant").orEmpty())
    return JsonObject(epoch.filterKeys { it == "n" || it == "claimant" }).takeIf { valid }
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content

private const val RETRY_AFTER_MS = 2_000L
private val retryHint = JsonPrimitive(RETRY_AFTER_MS)
private val nodeId = Regex("[0-9a-f]{64}")
