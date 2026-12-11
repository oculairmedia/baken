package com.letta.mobile.data.controller.node.iroh.voice.v2.turn

/** Rows read for one live handoff: the newest conversation turns, enough for several screens of chat. */
internal const val LIVE_CONTEXT_ROWS = 64

/**
 * Who the voice speaks as, plus the conversation's own title. The name, persona line and title are already cleaned: one
 * line, no markup characters (the voice server wraps the prompt in `<system>` tags), and short enough for the pinned prompt.
 * [identity] is the agent's own persona block in its own words ([PersonaMemory]), cleaned for voice but not yet fitted to
 * any budget: only a contract plugin, whose manifest sizes it, is told it; the legacy adapter keeps the one-line [persona].
 * [identityBlock] is the agent's short shared `identity` block ([PersonaMemory.identityBlockOf]), already cleaned and capped; it
 * opens and closes a contract plugin's instructions and, like [identity], never reaches the legacy adapter.
 */
internal data class LiveMeta(
    val agentName: String? = null,
    val persona: String? = null,
    val title: String? = null,
    val identity: String? = null,
    val identityBlock: String? = null,
) {
    val hasIdentity: Boolean get() = agentName != null || persona != null || identity != null || identityBlock != null

    companion object {
        fun of(
            name: String?,
            description: String?,
            title: String?,
            identity: String? = null,
            identityBlock: String? = null,
        ) = LiveMeta(
            agentName = name?.let { cleanLine(it, NAME_CHARS) },
            persona = description?.let { cleanLine(firstSentence(it), PERSONA_CHARS) },
            title = title?.let { cleanLine(it, TITLE_CHARS) }?.takeUnless(::isGenericTitle),
            identity = identity?.takeIf { it.isNotBlank() },
            identityBlock = identityBlock?.takeIf { it.isNotBlank() },
        )
    }
}

internal const val NAME_CHARS = 48
internal const val PERSONA_CHARS = 120
internal const val TITLE_CHARS = 80

private val whitespace = Regex("\\s+")
private val markup = Regex("[<>\\p{Cntrl}]")
/** Titles that name no topic: the dedicated voice chat's own and the placeholders a client gives an unnamed chat. */
private val genericTitles = setOf(
    "voice",
    "untitled",
    "default",
    "new conversation",
    "conversation",
)

private fun isGenericTitle(title: String) = title.lowercase() in genericTitles

internal fun cleanLine(raw: String, maxChars: Int): String? {
    val line = whitespace.replace(markup.replace(raw, " "), " ").trim()
    if (line.isEmpty()) return null
    val points = line.codePoints().toArray()
    return if (points.size <= maxChars) line else String(points, 0, maxChars).trim()
}

private val sentenceBreak = Regex("(?<=[.!?])\\s+|(?<=[\u3002\uff01\uff1f])|\\n")

/** The first sentence of [text], which is where a one-line persona or a question lives in every language. */
internal fun firstSentence(text: String): String = text.trim().split(sentenceBreak, limit = 2).first()
