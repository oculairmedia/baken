package ca.oculair.baken.data.node.control

/**
 * What a constellation chose for failover, as the shared UI reads it: another device takes over by itself once the
 * holder has been out of reach for a window, or only when a person says so. It mirrors the core's setting
 * (placement-v1 P-46); the host maps the core's value onto it.
 */
internal sealed interface FailoverChoice {
    /** A candidate takes the agent over by itself after the holder has been unreachable for [afterMs]. */
    data class Automatic(val afterMs: Long) : FailoverChoice

    /** Only a person takes the agent over. */
    data object Manual : FailoverChoice
}

/**
 * A tool call the old holder started and never reported finished (log-v1 `uncertain`). After a takeover it may or may
 * not have taken effect, so it may run a second time.
 *
 * @property idempotencyKey the key the call carried.
 * @property toolCallId the tool call, which is what a person recognises.
 * @property conversationId the conversation it ran in.
 */
internal data class UncertainToolCall(val idempotencyKey: String, val toolCallId: String, val conversationId: String)

/**
 * The words of the takeover confirmation.
 *
 * @property title what is being asked.
 * @property body what a takeover does.
 * @property mayRepeat what may run a second time, or null when nothing was left unfinished.
 */
internal data class TakeoverPrompt(val title: String, val body: String, val mayRepeat: String?)

/**
 * Plain text for manual takeover and the failover setting. Strings and model only: no UI is built here, so every
 * host shows the same words (the owner rule: no unshared frontend or logic).
 */
internal object TakeoverText {
    private const val MS_PER_SECOND = 1_000L
    private const val SECONDS_PER_MINUTE = 60L
    private const val MINUTES_PER_HOUR = 60L

    /** The setting in one sentence. */
    fun setting(choice: FailoverChoice): String = when (choice) {
        is FailoverChoice.Automatic ->
            "Another device takes over by itself after this one has been out of reach for ${window(choice.afterMs)}."
        FailoverChoice.Manual -> "Another device only takes over when you tell it to."
    }

    /** [ms] in the largest whole unit (hours, minutes, seconds), never below one second. */
    fun window(ms: Long): String {
        val seconds = maxOf(1L, ms / MS_PER_SECOND)
        val minutes = seconds / SECONDS_PER_MINUTE
        val hours = minutes / MINUTES_PER_HOUR
        return when {
            seconds % SECONDS_PER_MINUTE != 0L -> unit(seconds, "second")
            minutes % MINUTES_PER_HOUR != 0L -> unit(minutes, "minute")
            else -> unit(hours, "hour")
        }
    }

    /** The confirmation for taking the agent over on [device]; [uncertain] is what the old holder left unfinished. */
    fun confirm(device: String, uncertain: List<UncertainToolCall>): TakeoverPrompt = TakeoverPrompt(
        title = "Take over on $device?",
        body = "$device will start where the last device left off. The device that held the agent stops.",
        mayRepeat = repeatNotice(uncertain),
    )

    /**
     * One line per unfinished call, ordered by tool call. Every device that reads the log shows the same list, so the
     * person sees the same warning wherever they look.
     */
    fun uncertainList(uncertain: List<UncertainToolCall>): List<String> =
        uncertain.sortedBy { it.toolCallId }.map { "${it.toolCallId} in ${it.conversationId}" }

    /** The words for the host's refusal [code]; a code the contract does not name never reaches the person. */
    fun refusal(code: String): String = REFUSALS[code] ?: "Couldn't take over. Try again."

    private fun repeatNotice(uncertain: List<UncertainToolCall>): String? {
        if (uncertain.isEmpty()) return null
        val lines = uncertainList(uncertain).joinToString("; ")
        return "${unit(uncertain.size.toLong(), "action")} may run a second time: $lines."
    }

    private fun unit(count: Long, noun: String): String = if (count == 1L) "1 $noun" else "$count ${noun}s"

    private val REFUSALS = mapOf(
        "unknown_agent" to "This device has no copy of the agent yet.",
        "already_holder" to "This device already runs the agent.",
        "no_takeover" to "This device isn't allowed to take over agents.",
        "no_execute" to "This device isn't allowed to run agents.",
        "not_active" to "This device is no longer part of the constellation.",
        "busy" to "The agent is moving or starting. Try again in a moment.",
        "quorum_unsupported" to "This constellation needs several devices to agree, and taking over by hand can't ask them yet.",
    )
}
