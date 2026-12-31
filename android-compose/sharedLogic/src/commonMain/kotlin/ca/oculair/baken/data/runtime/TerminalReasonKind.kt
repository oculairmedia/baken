package ca.oculair.baken.data.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import ca.oculair.baken.data.runtime.delivery.DeliveryFailureNotices
import ca.oculair.baken.data.runtime.delivery.INPUT_DELIVERY_UNCONFIRMED_REASON
import ca.oculair.baken.data.runtime.delivery.INPUT_NOT_ENQUEUED_MARKER

/**
 * Sanitized classification of a terminal failure reason.
 * Returns a fixed category token, never any substring of the reason itself,
 * so the no-secrets guarantee is preserved. Categories mirror the
 * failure families letta-code actually produces (run error details and
 * provider passthroughs) — extend [TERMINAL_REASON_FAMILIES] as new families
 * are identified.
 */
internal fun terminalReasonKind(reason: String?): String? {
    if (reason.isNullOrBlank()) return null
    DeliveryFailureNotices.holderRefusalKind(reason)?.let { return it }
    if (rejectedProviderLogin(reason.trim())) return "provider_login"
    val r = reason.lowercase()
    return TERMINAL_REASON_FAMILIES.firstOrNull { r.isIn(it) }?.kind ?: "other"
}

/** A failure family: matched when the reason contains any of [anyOf], or all of [allOf]. */
private class ReasonFamily(
    val kind: String,
    val anyOf: List<String> = emptyList(),
    val allOf: List<String> = emptyList(),
)

private fun String.isIn(family: ReasonFamily): Boolean =
    family.anyOf.any { it in this } || (family.allOf.isNotEmpty() && family.allOf.all { it in this })

/** Order matters: specific families are matched before generic ones. */
private val TERMINAL_REASON_FAMILIES = listOf(
    // The engine's own text for a closed delivery gate; first, so no generic family claims it.
    ReasonFamily(DeliveryFailureNotices.DELIVERY_UNCONFIRMED_KIND, anyOf = listOf(INPUT_DELIVERY_UNCONFIRMED_REASON.lowercase())),
    // Provider refusal surfaced as an OpenAI-compat finish_reason
    // (e.g. "Model provider error: Provider finish_reason: content_filter").
    // OpenAI refuses a prompt before answering, as an error text instead of a finish_reason.
    ReasonFamily(
        "content_filter",
        anyOf = listOf("content_filter", "refusal", "invalid_prompt", "flagged as potentially violating"),
    ),
    // letta-mobile-qygvv.16: SESSION_LOST_TERMINAL_REASON, before the generic families it
    // would otherwise fall into.
    ReasonFamily("connection_lost", anyOf = listOf("connection lost")),
    ReasonFamily("approval_pending", anyOf = listOf("waiting for approval")),
    ReasonFamily("invalid_tool_call_ids", anyOf = listOf("invalid tool call ids")),
    // letta-mobile-6vf4r: the host's rejection of a send into a conversation whose turn another
    // device runs ([isTurnAlreadyActiveMessage]); the send never started. Before conversation_busy.
    ReasonFamily(TurnFailureNotices.OTHER_DEVICE_BUSY_KIND, anyOf = listOf("already active", "already busy")),
    ReasonFamily("conversation_busy", allOf = listOf("conversation", "busy")),
    ReasonFamily("empty_response", anyOf = listOf("empty content in", "empty response")),
    // letta-mobile-bzvro.9 (F09): the actionable families. Credit before rate limiting: an
    // exhausted quota is often sent as a 429 too, and the fix is different (top up, not wait).
    ReasonFamily(
        "credit_limit",
        anyOf = listOf(
            "credit_limit", "credit limit", "insufficient credit", "insufficient_quota",
            "out of credits", "billing", "payment required", "credit balance is too low",
        ),
    ),
    ReasonFamily(
        "context_window_exceeded",
        anyOf = listOf(
            "context_window", "context window", "context length", "context_length", "maximum context",
            "prompt is too long", "too many tokens", "token limit",
        ),
    ),
    ReasonFamily(
        "model_not_supported",
        anyOf = listOf(
            "model_not_supported", "model not supported", "unsupported model", "model_not_found",
            "model not found", "not a supported model", "does not support this model",
            "access to this model", "access to the model", "permission_error", "model_access_denied",
        ),
    ),
    ReasonFamily("rate_limited", anyOf = listOf("rate limit", "rate_limit", "429", "overloaded", "529")),
    ReasonFamily(
        "network_error",
        anyOf = listOf(
            "network_error", "network error", "econnreset", "econnrefused", "enotfound", "etimedout",
            "socket hang up", "fetch failed", "connection reset", "connection refused", "connection error.",
        ),
    ),
    ReasonFamily("timeout", anyOf = listOf("timed out", "timeout")),
    ReasonFamily("provider_error", anyOf = listOf("model provider error", "provider")),
    ReasonFamily("aborted", anyOf = listOf("abort", "cancel", "interrupt")),
    // A refused user message whose error names no family above: last, so a busy host or a
    // provider error keeps its own actionable copy.
    ReasonFamily(DeliveryFailureNotices.ENQUEUE_FAILED_KIND, anyOf = listOf(INPUT_NOT_ENQUEUED_MARKER.trim().lowercase())),
)

/** A message mentioning authentication is not itself an authentication error. */
private fun rejectedProviderLogin(reason: String): Boolean {
    if (reason == "authentication_error") return true
    val body = reason.removePrefix("401 ")
    if (!body.startsWith('{')) return false
    val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return false
    return root.hasLoginError()
}

private fun JsonObject.hasLoginError(): Boolean {
    var envelope = this
    while (true) {
        if (envelope.hasConflictingStatus()) return false
        envelope = envelope["error"] as? JsonObject ?: break
    }
    return envelope.hasLoginCode() || envelope["message"] == NORMALIZED_LOGIN || envelope["detail"] == NORMALIZED_LOGIN
}

private fun JsonObject.hasConflictingStatus(): Boolean =
    listOfNotNull(this["status"], this["statusCode"], this["status_code"]).any { (it as? JsonPrimitive)?.content != "401" }

private fun JsonObject.hasLoginCode(): Boolean =
    listOf(this["type"], this["code"]).any { (it as? JsonPrimitive)?.content in LOGIN_CODES }

private val NORMALIZED_LOGIN = JsonPrimitive("authentication_error")
private val LOGIN_CODES = setOf("authentication_error", "invalid_api_key", "api_key_invalid")
