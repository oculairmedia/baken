package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

/** Opt-out switch for the chat excerpt of a live call: on unless `BAKEN_LIVE_CONTEXT` is `0`, `false` or `off`. */
internal fun liveContextEnabled(env: (String) -> String? = System::getenv): Boolean =
    env("BAKEN_LIVE_CONTEXT")?.trim()?.lowercase() !in setOf("0", "false", "off")

/**
 * Who the voice speaks as, plus the conversation's own title. Every field is already cleaned: one line, no markup
 * characters (the voice server wraps the prompt in `<system>` tags), and short enough for the pinned prompt.
 */
internal data class LiveMeta(
    val agentName: String? = null,
    val persona: String? = null,
    val title: String? = null,
) {
    val hasIdentity: Boolean get() = agentName != null || persona != null

    companion object {
        fun of(name: String?, description: String?, title: String?) = LiveMeta(
            agentName = name?.let { cleanLine(it, NAME_CHARS) },
            persona = description?.let { cleanLine(firstSentence(it), PERSONA_CHARS) },
            title = title?.let { cleanLine(it, TITLE_CHARS) }?.takeUnless(::isGenericTitle),
        )
    }
}

internal fun interface LiveMetaReader {
    suspend fun read(mayRead: () -> Boolean): LiveMeta

    companion object {
        val None = LiveMetaReader { LiveMeta() }
    }
}

internal const val NAME_CHARS = 48
internal const val PERSONA_CHARS = 120
internal const val TITLE_CHARS = 80

private val whitespace = Regex("\\s+")
private val markup = Regex("[<>\\p{Cntrl}]")
private val genericTitles = setOf("voice", "new conversation", "untitled", "default", "conversation")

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
