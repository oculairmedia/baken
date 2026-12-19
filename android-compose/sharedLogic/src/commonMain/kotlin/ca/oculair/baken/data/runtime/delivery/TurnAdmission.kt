package ca.oculair.baken.data.runtime.delivery

import kotlinx.serialization.json.JsonObject

/** RH-3a. Only a continuation of an existing turn can bypass a closed placement gate. */
internal suspend fun placementForOperation(
    operation: String,
    check: suspend () -> JsonObject?,
): JsonObject? = when (operation) {
    "approval_response", "tool_result", "abort_message" -> null
    else -> check()
}
