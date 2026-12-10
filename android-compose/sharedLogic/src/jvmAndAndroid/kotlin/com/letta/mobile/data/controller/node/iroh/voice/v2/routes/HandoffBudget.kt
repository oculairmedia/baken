package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.voice.backend.manifest.ContextBudget
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr

/** An estimated token count in the unit of [estimateTokens], so a budget can never be mistaken for a character or byte count. */
@JvmInline
internal value class Tokens(val count: Int) : Comparable<Tokens> {
    override fun compareTo(other: Tokens): Int = count.compareTo(other.count)

    operator fun plus(other: Tokens) = Tokens(count + other.count)

    operator fun minus(other: Tokens) = Tokens(count - other.count)

    /** [share] percent of this, never below one token. */
    fun percent(share: Int) = Tokens(maxOf(1, count * share / PERCENT))

    companion object {
        private const val PERCENT = 100
        fun of(text: String) = Tokens(estimateTokens(text))
    }
}

/**
 * How many estimated tokens a live voice engine lets the host spend on the chat handoff: the summary and the recent turns,
 * net of the engine's own fixed overhead and of the persona. It is the engine's number, not the host's: PersonaPlex pins
 * its whole prompt in 512 frames, another engine will allow more. Its shape is the voice backend plugin manifest's
 * `context.max_tokens` (voice-backend-plugin-v1, the manifest's own [ContextBudget]), so a plugin can supply it:
 * [fromManifest] is that conversion.
 *
 * Every size the composer uses is a share of [maxTokens], so one value scales the whole handoff: a larger budget keeps
 * more turns and a longer summary, a smaller one fewer, with no other constant to retune.
 */
internal data class HandoffBudget(val maxTokens: Tokens) {
    val evidence: Tokens get() = maxTokens.percent(EVIDENCE_SHARE)
    val summary: Tokens get() = maxTokens - evidence
    val span: Tokens get() = maxTokens.percent(SPAN_SHARE)
    val pinned: Tokens get() = maxTokens.percent(PINNED_SHARE)
    val minSpan: Tokens get() = maxTokens.percent(MIN_SPAN_SHARE)
    val item: Tokens get() = maxTokens.percent(ITEM_SHARE)
    val minItem: Tokens get() = maxTokens.percent(MIN_ITEM_SHARE)
    val lead: Tokens get() = maxTokens.percent(LEAD_SHARE)
    val gist: Tokens get() = maxTokens.percent(GIST_SHARE)
    val minGist: Tokens get() = maxTokens.percent(MIN_GIST_SHARE)
    val gistScoreCap: Tokens get() = maxTokens.percent(GIST_SCORE_SHARE)
    val compaction: Tokens get() = maxTokens.percent(COMPACTION_SHARE)

    companion object {
        /** What PersonaPlex can take today: 200 handoff tokens beside its identity and style inside 512 pinned frames. */
        val PERSONAPLEX = HandoffBudget(Tokens(200))
        val DEFAULT = PERSONAPLEX
        /** From too small to say anything to the largest context a cascade backend's manifest declares (6000 today) with room. */
        val RANGE = Tokens(40)..Tokens(32_000)
        const val ENV = "BAKEN_LIVE_CONTEXT_TOKENS"

        private const val EVIDENCE_SHARE = 50
        private const val SPAN_SHARE = 28
        private const val PINNED_SHARE = 25
        private const val MIN_SPAN_SHARE = 5
        private const val ITEM_SHARE = 7
        private const val MIN_ITEM_SHARE = 2
        private const val LEAD_SHARE = 3
        private const val GIST_SHARE = 22
        private const val MIN_GIST_SHARE = 6
        private const val GIST_SCORE_SHARE = 20
        private const val COMPACTION_SHARE = 14

        /** A budget from a plain number, or null when it is outside [RANGE]: too small to say anything, or not a real engine. */
        fun of(tokens: Int?): HandoffBudget? = tokens?.let(::Tokens)?.takeIf { it in RANGE }?.let(::HandoffBudget)

        /**
         * From a plugin manifest's `context.max_tokens`, which covers the persona as well: what is left after the
         * [personaTokens] the host sends is the handoff's.
         */
        fun netOfPersona(manifestMaxTokens: Int, personaTokens: Int): HandoffBudget? = of(manifestMaxTokens - personaTokens)

        /**
         * From a voice backend plugin's manifest (voice-backend-plugin-v1 section 8): its `context.max_tokens` less the
         * [persona] the host will send. Null when the persona leaves too little for any handoff, which the contract calls a
         * configuration error caught when the plugin is selected. The manifest's `max_chars` second bound is not applied here.
         */
        fun fromManifest(context: ContextBudget, persona: String): HandoffBudget? =
            netOfPersona(context.maxTokens, estimateTokens(persona))

        /**
         * The host's configured budget: [ENV] when it is a whole number in [RANGE], else [DEFAULT]. An invalid value is
         * reported and ignored, never half-applied, so a typo cannot turn the handoff off or past the engine's limit.
         */
        fun fromEnvironment(env: (String) -> String? = System::getenv): HandoffBudget {
            val raw = env(ENV)?.trim()?.takeIf { it.isNotEmpty() } ?: return DEFAULT
            val parsed = of(raw.toIntOrNull())
            if (parsed == null) {
                Telemetry.event(
                    "VoiceLiveRoutes", "live.context.budget.invalid", "env" attr ENV,
                    "range" attr "${RANGE.start.count}..${RANGE.endInclusive.count}", level = Telemetry.Level.WARN,
                )
            }
            return parsed ?: DEFAULT
        }
    }
}
