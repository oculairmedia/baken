package com.letta.mobile.data.voice.alba.wire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** What triage decided for an utterance. */
enum class TriageRoute {
    /** Not for the assistant, or too short to act on: nothing is spoken or dispatched. */
    IGNORE,

    /** Answered without a call: a spoken lookup, a quick action, or timer status. */
    DIRECT,

    /** Needs a conversation: a live duplex call seeded with the utterance. */
    ESCALATE,

    /** This device does not own the lease (or lost it while the utterance was routed). */
    BUSY,

    /** Triage failed upstream (HTTP 502). */
    ERROR,

    /** The server sent a route this client does not know; treat it as a failed triage. */
    UNKNOWN,
}

/** How an escalated call is seeded. */
enum class TriageSeed {
    /** The server holds the utterance; open the call with `hf_turn=<rid>`. */
    PREFILL,

    /** The device must replay its own utterance audio into the call. */
    REPLAY,

    /** No seed was announced (or an unknown one). */
    NONE,
}

/** The kind of a quick action or a timer-status answer. */
enum class QuickActionType {
    /** A timer, alarm or reminder to schedule on the device. */
    SET,

    /** Cancel timers, alarms or reminders. */
    CANCEL,

    /** Answer from the device's own timer list. */
    STATUS,

    /** The server sent a type this client does not know. */
    UNKNOWN,
}

/** The probabilities behind a decision, each 0..1 (`action` is a name). */
@Serializable
data class TriageProbs(
    /** The speaker is addressing the assistant. */
    val addressed: Double? = null,
    /** The utterance needs a back-and-forth. */
    @SerialName("needs_dialogue") val needsDialogue: Double? = null,
    /** The utterance needs a lookup. */
    @SerialName("needs_lookup") val needsLookup: Double? = null,
    /** The utterance is more than small talk. */
    @SerialName("needs_agent") val needsAgent: Double? = null,
    /** The answer is more than a quick fact. */
    @SerialName("explanation_needed") val explanationNeeded: Double? = null,
    /** `none`, `alarm`, `timer`, `reminder` or `cancel`. */
    val action: String? = null,
)

/** Where triage spent its time, in seconds; any key may be missing. */
@Serializable
data class TriageTiming(
    /** Speech to text. */
    @SerialName("stt_s") val sttSeconds: Double? = null,
    /** The typed decisions. */
    @SerialName("jev_s") val decisionSeconds: Double? = null,
    /** The whole request. */
    @SerialName("total_s") val totalSeconds: Double? = null,
)

/** The lease as triage saw it. */
@Serializable
data class TriageLease(
    /** The epoch the turn ran under. */
    val epoch: LeaseEpoch,
    /** The server's TTL in seconds. */
    @SerialName("ttl_s") val ttlSeconds: Double? = null,
)

/**
 * A quick action the device runs itself (`actions.to_event`), or a timer-status question it answers
 * from its own list. Unknown keys are ignored.
 */
@Serializable
data class QuickAction(
    /** `action.set`, `action.cancel` or `action.status`; see [actionType]. */
    val type: String,
    /** `timer`, `alarm`, `reminder`, `cancel`; for status also `all`. */
    val kind: String? = null,
    /** A name such as `pasta timer`; `timer` when unnamed. */
    val label: String? = null,
    /** When to fire, epoch seconds. */
    @SerialName("fire_at") val fireAt: Double? = null,
    /** The duration in seconds, for timers. */
    val seconds: Long? = null,
    /** `weekdays` for a recurring alarm. */
    val recurs: String? = null,
    /** What a cancel applies to. */
    @SerialName("cancel_kind") val cancelKind: String? = null,
    /** The named timer a cancel applies to. */
    @SerialName("cancel_label") val cancelLabel: String? = null,
    /** The server's confirmation sentence. */
    val say: String? = null,
    /** Diagnostic probabilities the server includes; ignored. */
    @SerialName("needs_lookup") val needsLookup: Double? = null,
    /** Diagnostic; ignored. */
    @SerialName("needs_agent") val needsAgent: Double? = null,
    /** Diagnostic; ignored. */
    @SerialName("explanation_needed") val explanationNeeded: Double? = null,
    /** Diagnostic; ignored. */
    val debug: JsonObject? = null,
) {
    /** The action's type. */
    val actionType: QuickActionType
        get() = when (type) {
            "action.set" -> QuickActionType.SET
            "action.cancel" -> QuickActionType.CANCEL
            "action.status" -> QuickActionType.STATUS
            else -> QuickActionType.UNKNOWN
        }
}

/**
 * The answer of `POST /hf/triage`. [transcript] is the user's words and prints as its length only.
 * A `502` answers `route: "error"` with [error] set.
 */
@Serializable
data class TriageResponse(
    /** The route's wire name; see [routeKind]. */
    val route: String,
    /** The reason's wire name (an open set). */
    val why: String? = null,
    /** What the user said; never log it. */
    val transcript: AlbaText? = null,
    /** The probabilities behind the decision. */
    val probs: TriageProbs? = null,
    /** Where the time went. */
    val timing: TriageTiming? = null,
    /** The lease the turn ran under. */
    val lease: TriageLease? = null,
    /** The direct job to follow. */
    val job: AlbaJobId? = null,
    /** The line to speak first; empty when the device speaks its own sentence. */
    val ack: String? = null,
    /** `caller`, `toolfirst` or `normal`. */
    val mode: String? = null,
    /** The answer began before the utterance ended. */
    val speculative: Boolean? = null,
    /** The quick action or timer-status request. */
    val action: QuickAction? = null,
    /** `prefill` or `replay`; see [seedKind]. */
    val seed: String? = null,
    /** This is the stored first decision of a retried request id. */
    val replayed: Boolean? = null,
    /** Present with [TriageRoute.ERROR]. */
    val error: String? = null,
) {
    /** The decided route. */
    val routeKind: TriageRoute
        get() = when (route) {
            "ignore" -> TriageRoute.IGNORE
            "direct" -> TriageRoute.DIRECT
            "escalate" -> TriageRoute.ESCALATE
            "busy" -> TriageRoute.BUSY
            "error" -> TriageRoute.ERROR
            else -> TriageRoute.UNKNOWN
        }

    /** How an escalation is seeded. */
    val seedKind: TriageSeed
        get() = when (seed) {
            "prefill" -> TriageSeed.PREFILL
            "replay" -> TriageSeed.REPLAY
            else -> TriageSeed.NONE
        }

    /** Whether the decision is a timer or alarm status question. */
    val isTimerStatus: Boolean get() = action?.actionType == QuickActionType.STATUS

    override fun toString(): String = "TriageResponse(route=$route, why=$why, job=$job, seed=$seed, replayed=$replayed)"
}
