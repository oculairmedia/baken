package com.letta.mobile.data.voice.backend.port

import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.wire.ContextPayload
import com.letta.mobile.data.voice.backend.wire.ContextTurn
import com.letta.mobile.data.voice.backend.wire.PersonaPayload

/** The chat a call may be told about: a [summary] of the older turns and the [turns] quoted verbatim, oldest first. */
internal class ChatHandoff(val summary: String?, val turns: List<ContextTurn>)

/**
 * Who the voice is: the agent's [agentName], its one-line [personaLine] (its description), and its own persona block in its own
 * words ([ownWords]) when one was read from memory.
 */
internal class VoiceIdentity(val agentName: String?, val personaLine: String?, val ownWords: String? = null)

/** What a contract plugin is told in `session.open`: the call's [persona], its [context] when the chat may go out, the [agentName]. */
internal class ContractPrompt(
    val persona: PersonaPayload,
    val context: ContextPayload?,
    /** The agent's display name, for the plugin to answer "who am I talking to?"; never a reason to introduce itself. */
    val agentName: String?,
)

/**
 * Writes the persona and context of a contract plugin's `session.open` (voice-backend-plugin-v1 sections 8 and 9) from the
 * identity and chat the host prepared for the call. Nothing here names a backend or an identity of its own: the agent's name,
 * persona line and persona block come from the agent, and the size is the plugin manifest's.
 *
 * The voice and the agent are one entity. When the agent's own persona block was read ([identity]), the voice is told it in the
 * agent's own first-person words, framed so the voice reads it as itself, and fitted to [personaRoom]: [PERSONA_SHARE_PERCENT] of
 * the manifest's budget, the rest left for the chat. Without a persona block, or without a manifest to size it by, the voice gets
 * today's one line.
 */
internal object ContractPrompts {
    /** The sentence that makes the voice the agent without announcing it; part of the identity, never of a style. */
    const val NO_INTRODUCTION = "Don't introduce yourself or say your name unless asked."

    /** The line that tells the voice the persona below is itself, not a character to play. */
    const val OWN_WORDS = "This is you, in your own words. You are speaking by voice: same self, quicker and more conversational."

    /** The share of the manifest's `context.max_tokens` (and `context.max_chars`) the persona may take; the rest is the chat's. */
    const val PERSONA_SHARE_PERCENT = 35

    private const val PERCENT = 100
    private const val PARAGRAPH = "\n\n"
    private const val NEUTRAL =
        "You are the voice of the user's own assistant, speaking with the user by voice. Speak naturally and briefly."
    private const val SENTENCE_END = ".!?\u3002\uff01\uff1f"

    /**
     * Persona text for the agent called [agentName] with the one-line [personaLine]; without a name, the neutral voice of the
     * user's own assistant. With the agent's own [identity] text and a [manifest] to size it by, that text in its own words,
     * cut to [personaRoom]. Either way it carries [NO_INTRODUCTION] and `introduce_by_name` false.
     */
    fun persona(
        agentName: String?,
        personaLine: String?,
        identity: String? = null,
        manifest: PluginManifest? = null,
    ): PersonaPayload {
        val own = if (identity == null || manifest == null) null else ownWords(agentName, identity, personaRoom(manifest))
        val text = own ?: oneLine(agentName, personaLine)
        return PersonaPayload(text, introduceByName = false)
    }

    /** The prompt for the agent [who] is, and the [chat] fitted to [manifest] (no chat without a manifest to size it by). */
    fun assemble(who: VoiceIdentity, chat: ChatHandoff?, manifest: PluginManifest?): ContractPrompt {
        val persona = persona(who.agentName, who.personaLine, who.ownWords, manifest)
        val context = if (chat == null || manifest == null) null else Fitted(persona.text, chat, manifest).payload()
        return ContractPrompt(persona, context, who.agentName)
    }

    /**
     * The characters the persona may take under [manifest]: [PERSONA_SHARE_PERCENT] of `context.max_tokens` by the manifest's
     * own tokenizer hint, and of `context.max_chars` when it has one, and never more than `persona.max_chars`.
     */
    fun personaRoom(manifest: PluginManifest): Int {
        val tokenizer = manifest.context.tokenizer
        val tokens = manifest.context.maxTokens * PERSONA_SHARE_PERCENT / PERCENT
        var chars = (tokens * tokenizer.approxCharsPerToken / (1.0 + tokenizer.estimateMargin)).toInt().coerceAtLeast(0)
        while (chars > 0 && tokenizer.estimateTokens(chars) > tokens) chars--
        val shareOfChars = manifest.context.maxChars?.let { it * PERSONA_SHARE_PERCENT / PERCENT } ?: chars
        return minOf(chars, shareOfChars, manifest.persona.maxChars ?: chars)
    }

    private fun oneLine(agentName: String?, personaLine: String?): String {
        val who = agentName?.let { "You are $it, speaking with the user by voice." } ?: NEUTRAL
        return listOfNotNull(who, personaLine?.let(::sentence), NO_INTRODUCTION).joinToString(" ")
    }

    /** The framed [identity] within [room] characters; null when not even its first sentence fits (the one line is used). */
    private fun ownWords(agentName: String?, identity: String, room: Int): String? {
        val head = listOfNotNull(agentName?.let { "You are $it." }, OWN_WORDS).joinToString(" ")
        val frame = head.length + NO_INTRODUCTION.length + 2 * PARAGRAPH.length
        val body = PersonaTrim.fit(identity, room - frame) ?: return null
        return listOf(head, body, NO_INTRODUCTION).joinToString(PARAGRAPH)
    }

    private fun sentence(line: String) = if (line.last() in SENTENCE_END) line else "$line."
}

/**
 * Cuts a persona to a number of characters at a paragraph boundary, else a line or sentence boundary, keeping the first sections
 * (who it is, how it speaks) over later ones. Never cuts inside a sentence, and never ends on a section lead-in (`How I sound:`).
 */
internal object PersonaTrim {
    private val paragraphs = Regex("\\n{2,}")
    private val sentences = Regex("(?<=[.!?])\\s+|(?<=[\u3002\uff01\uff1f])|\\n")

    /** [text] within [maxChars], or null when not even its first sentence fits. */
    fun fit(text: String, maxChars: Int): String? {
        if (maxChars <= 0) return null
        if (text.length <= maxChars) return text
        val all = text.split(paragraphs)
        val kept = StringBuilder()
        var next = 0
        while (next < all.size && kept.length + separatorFor(kept).length + all[next].length <= maxChars) {
            kept.append(separatorFor(kept)).append(all[next])
            next++
        }
        if (next < all.size) appendSentences(kept, separatorFor(kept), all[next], maxChars)
        return kept.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun separatorFor(kept: StringBuilder) = if (kept.isEmpty()) "" else "\n\n"

    /** As many leading sentences of [paragraph] as fit, one per line where the paragraph had lines; none on a dangling lead-in. */
    private fun appendSentences(kept: StringBuilder, separator: String, paragraph: String, maxChars: Int) {
        val lines = paragraph.lines()
        val partial = StringBuilder()
        for (line in lines) {
            for (piece in line.split(sentences).filter { it.isNotBlank() }) {
                val joiner = when {
                    partial.isEmpty() -> ""
                    partial.endsWith("\n") -> ""
                    else -> " "
                }
                if (kept.length + separator.length + partial.length + joiner.length + piece.length > maxChars) {
                    finish(kept, separator, partial)
                    return
                }
                partial.append(joiner).append(piece.trim())
            }
            partial.append("\n")
        }
        finish(kept, separator, partial)
    }

    private fun finish(kept: StringBuilder, separator: String, partial: StringBuilder) {
        val lines = partial.toString().trimEnd().lines().toMutableList()
        while (lines.isNotEmpty() && lines.last().trimEnd().endsWith(":")) lines.removeAt(lines.lastIndex)
        val text = lines.joinToString("\n").trim()
        if (text.isNotEmpty()) kept.append(separator).append(text)
    }
}

/**
 * A chat cut down to the manifest's two bounds over persona, summary and turns together, in the contract's order: the oldest
 * turns go first, then the summary is shortened, then dropped. The persona is never shortened.
 */
private class Fitted(private val persona: String, chat: ChatHandoff, private val manifest: PluginManifest) {
    private val original = chat.summary
    private var summary = original
    private var turns = chat.turns

    fun payload(): ContextPayload? {
        while (!fits() && turns.isNotEmpty()) turns = turns.drop(1)
        var keep = original?.length ?: 0
        while (!fits() && summary != null) {
            keep /= 2
            summary = original?.take(keep)?.trimEnd()?.takeIf { it.isNotEmpty() }
        }
        if (summary == null && turns.isEmpty()) return null
        return ContextPayload(summary, turns, tokens())
    }

    private fun chars() = persona.length + (summary?.length ?: 0) + turns.sumOf { it.text.length }

    private fun tokens() = manifest.context.tokenizer.estimateTokens(chars())

    private fun fits() = tokens() <= manifest.context.maxTokens && withinChars()

    private fun withinChars() = manifest.context.maxChars?.let { chars() <= it } ?: true
}
