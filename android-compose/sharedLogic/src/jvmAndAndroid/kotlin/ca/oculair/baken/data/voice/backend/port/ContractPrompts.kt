package ca.oculair.baken.data.voice.backend.port

import ca.oculair.baken.data.voice.backend.manifest.PluginManifest
import ca.oculair.baken.data.voice.backend.wire.ContextPayload
import ca.oculair.baken.data.voice.backend.wire.ContextTurn
import ca.oculair.baken.data.voice.backend.wire.PersonaPayload

/** The characters a persona spends of a plugin's budget: its text and its closing (contract section 8 rule 1). */
internal fun PersonaPayload.chars(): Int = text.length + (closing?.length ?: 0)

/** The chat a call may be told about: a [summary] of the older turns and the [turns] quoted verbatim, oldest first. */
internal class ChatHandoff(val summary: String?, val turns: List<ContextTurn>)

/**
 * Who the voice is: the agent's [agentName], its one-line [personaLine] (its description), its own persona block in its own
 * words ([ownWords]) when one was read from memory, and its short shared `identity` block ([identityBlock]) when it has one.
 */
internal class VoiceIdentity(
    val agentName: String?,
    val personaLine: String?,
    val ownWords: String? = null,
    val identityBlock: String? = null,
)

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
 * the manifest's budget, the rest left for the chat. Before those words come the agent's [identityRules], short and explicit
 * (a small voice model skims long persona prose and calls itself "just the agent"); they are reserved first and never trimmed,
 * the persona block is cut instead. Without a persona block, or without a manifest to size it by, the voice gets today's one line.
 *
 * The identity opens and closes the model's instructions (contract section 9 rule 5): a small duplex model weighs the start and
 * the end of its prompt over the middle, and the plugin's style, tool rules and the prior chat follow the persona. When the agent
 * has a short `identity` memory block (shared with the chat agent, which carries it as a system block), that block IS the
 * identity: it opens `persona.text` in place of the generated rules and, verbatim, is `persona.closing`. The same words twice,
 * not a paraphrase, because they are the agent's own and nothing here should write identity the agent did not. Without one,
 * the generated rules open the persona and their compact form, one paragraph, closes it. Identity and closing are reserved
 * first inside the persona's share and never trimmed; the persona block is cut, then dropped, and the chat fits around both.
 */
internal object ContractPrompts {
    /** The sentence that makes the voice the agent without announcing it; part of the identity, never of a style. */
    const val NO_INTRODUCTION = "You are in a live call with the user now. Don't introduce yourself or say your name unless asked."

    /** The line that tells the voice the persona below is itself, not a character to play. */
    const val OWN_WORDS = "This is you, in your own words. You are speaking by voice: same self, quicker and more conversational."

    /** The share of the manifest's `context.max_tokens` (and `context.max_chars`) the persona may take; the rest is the chat's. */
    const val PERSONA_SHARE_PERCENT = 35

    private const val PERCENT = 100
    private const val NEUTRAL =
        "You are the voice of the user's own assistant, speaking with the user by voice. Speak naturally and briefly."
    private const val SENTENCE_END = ".!?\u3002\uff01\uff1f"

    /**
     * Persona text for the agent called [agentName] with the one-line [personaLine] and, when read, its persona block
     * ([identity]): [persona] of the same, without an identity block.
     */
    fun persona(
        agentName: String?,
        personaLine: String?,
        identity: String? = null,
        manifest: PluginManifest? = null,
    ): PersonaPayload = persona(VoiceIdentity(agentName, personaLine, identity), manifest)

    /**
     * Persona for the agent [who] is; without a name, the neutral voice of the user's own assistant. With a [manifest] to size it
     * by: the agent's identity block when it has one, else the identity rules when it has a persona block, opening the text and
     * restated in `closing`, then the persona block in its own words, all within [personaRoom] (text and closing together).
     * Otherwise its one line. Either way it carries [NO_INTRODUCTION] and `introduce_by_name` false.
     */
    fun persona(who: VoiceIdentity, manifest: PluginManifest?): PersonaPayload {
        val room = manifest?.let(::personaRoom)
        val block = who.identityBlock
        val own = who.ownWords
        val framed = when {
            room == null -> null
            block != null -> PersonaFraming.withBlock(block, own, room)
            own != null -> PersonaFraming.withRules(identityRules(who.agentName, own), identityRules(who.agentName, own, true), own, room)
            else -> null
        }
        return framed ?: PersonaPayload(oneLine(who.agentName, who.personaLine, room), introduceByName = false)
    }

    /** The prompt for the agent [who] is, and the [chat] fitted to [manifest] (no chat without a manifest to size it by). */
    fun assemble(who: VoiceIdentity, chat: ChatHandoff?, manifest: PluginManifest?): ContractPrompt {
        val persona = persona(who, manifest)
        val context = if (chat == null || manifest == null) null else Fitted(persona.chars(), chat, manifest).payload()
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

    /**
     * The one-line persona, within [room] characters when there is a manifest to size it by: the whole line when it fits, else
     * without the description, else without [NO_INTRODUCTION], else the shortest "You are X." cut to [room]. Never over the room
     * and never empty (a room of nothing is a manifest configuration error, caught when the plugin is selected).
     */
    private fun oneLine(agentName: String?, personaLine: String?, room: Int? = null): String {
        val who = agentName?.let { "You are $it, speaking with the user by voice." } ?: NEUTRAL
        val full = listOfNotNull(who, personaLine?.let(::sentence), NO_INTRODUCTION).joinToString(" ")
        if (room == null) return full
        val shortest = agentName?.let { "You are $it." } ?: NEUTRAL
        return sequenceOf(full, "$who $NO_INTRODUCTION", who, shortest).firstOrNull { it.length <= room }
            ?: shortest.take(room.coerceAtLeast(1)).trimEnd()
    }

    /**
     * The identity rules that lead the persona of the agent called [agentName] whose persona block reads [identity]: its name,
     * the [shortName] it answers to when asked, and what it never calls itself. Null without a name (the neutral voice). They
     * answer the name when asked and never ask the voice to volunteer it ([NO_INTRODUCTION] still closes the persona). [compact]
     * is the same rules in fewer words, for a manifest too small for the full ones beside the agent's own words.
     */
    fun identityRules(agentName: String?, identity: String, compact: Boolean = false): String? {
        val full = agentName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val short = shortName(full, identity)
        val formal = if (short == full) "" else " ($full when formal)"
        if (compact) {
            return "Your name is $short$formal. If asked your name, say \"$short\". Never say you have no name or are just " +
                "the agent, an AI, a model or a voice agent."
        }
        return "Your name is $short$formal. You are $full itself, the same one the user talks with in the chat; right now you " +
            "are speaking by voice. If the user asks your name or who you are, say \"$short\". Never say you have no name, that " +
            "you are just the agent, an AI, a model, a voice agent or a voice assistant, and never talk about what you are or " +
            "what you do not need (sleep, rest, feelings). Speak as $short, in the first person."
    }

    /**
     * The name the persona [identity] introduces itself by, only when that is unambiguous: the FIRST self-name introducer ("I'm",
     * "I am", "call me") of its first sentence, and only its clause (up to the next punctuation), which must be one capitalised
     * word that stands alone ("I'm Meri." or "I'm Meri, Meridian when formal"; never "I'm Canadian and ..." nor the multi-word
     * "I'm Ada Lovelace, ..."). Else, or when that word is [full], [full]: no later introducer ("I'm Ada Lovelace, I'm Canadian.",
     * "I'm Lester. I'm Canadian.") is ever read as a name.
     */
    fun shortName(full: String, identity: String): String {
        val first = identity.trimStart().split(paragraphBreak).first().split(sentenceBreak).first()
        val clause = selfIntroducer.find(first)?.groupValues?.get(1)?.trim() ?: return full
        val named = clause.takeIf { standaloneName.matches(it) } ?: return full
        return named.takeUnless { it.equals(full, ignoreCase = true) || it.length < 2 } ?: full
    }

    private val paragraphBreak = Regex("\\n{2,}")
    private val sentenceBreak = Regex("(?<=[.!?\u3002\uff01\uff1f])\\s+|\\n")
    private val selfIntroducer = Regex("(?:\\bI['\u2019]m|\\bI am|\\b[Cc]all me)\\s+([^.,;:!?\u2014(\u3002\uff0c]*)")
    private val standaloneName = Regex("\\p{Lu}[\\p{L}-]*")

    private fun sentence(line: String) = if (line.last() in SENTENCE_END) line else "$line."
}

/**
 * How the identity opens and closes the persona within its room: the identity (the agent's block, or the generated rules) and the
 * closing are reserved whole; the agent's persona block is cut to what is left, then dropped; only then the closing goes.
 */
private object PersonaFraming {
    private const val PARAGRAPH = "\n\n"

    /**
     * The agent's [block] opening the text and closing the instructions, then [ContractPrompts.OWN_WORDS] and the persona block
     * ([persona]) cut to what is left of [room], and [ContractPrompts.NO_INTRODUCTION]. Without room for any of the persona, the
     * block and [ContractPrompts.NO_INTRODUCTION] alone; without room for the closing either, no closing; then the block cut at a sentence;
     * null when not even its
     * first sentence fits (the one line, fitted, is used).
     */
    fun withBlock(block: String, persona: String?, room: Int): PersonaPayload? {
        val closed = room - block.length
        val cut = PersonaTrim.fit(block, room - PARAGRAPH.length - ContractPrompts.NO_INTRODUCTION.length)
        val tries = sequenceOf<() -> PersonaPayload?>(
            { persona?.let { framed(block, it, closed) }?.let { payload(it, block) } },
            { bare(block, closed)?.let { payload(it, block) } },
            { bare(block, room)?.let { payload(it, null) } },
            { cut?.let { bare(it, room) }?.let { payload(it, null) } },
        )
        return tries.firstNotNullOfOrNull { it() }
    }

    /**
     * The identity [rules] opening the persona block ([identity]) and their [compact] form closing the instructions, within
     * [room]: the full rules when they leave room for the first sentence of the agent's words, else the compact ones; then, with
     * the closing kept, the bare rules and [ContractPrompts.NO_INTRODUCTION] without the agent's words (the closing outlives the
     * persona prose, contract section 9 rule 5); only then, with no room left for the closing, the rules and the agent's words
     * without it. Null when not even the persona's first sentence fits (the one line is used).
     */
    fun withRules(rules: String?, compact: String?, identity: String, room: Int): PersonaPayload? {
        val heads = sequenceOf(rules, compact)
        val closed = room - (compact?.length ?: 0)
        val withWords = heads.mapNotNull { head -> framed(head, identity, closed)?.let { payload(it, compact) } }
        val bareRules = heads.mapNotNull { head -> head?.let { bare(it, closed) }?.let { payload(it, compact) } }
        val unclosed = heads.mapNotNull { head -> framed(head, identity, room)?.let { payload(it, null) } }
        return (if (compact == null) unclosed else withWords + bareRules + unclosed).firstOrNull()
    }

    private fun payload(text: String, closing: String?) = PersonaPayload(text, introduceByName = false, closing = closing)

    /** [head] (kept whole), the own-words line, [identity] cut to what is left of [room], the no-introduction line. */
    private fun framed(head: String?, identity: String, room: Int): String? {
        val lead = listOfNotNull(head, ContractPrompts.OWN_WORDS)
        val separators = (lead.size + 1) * PARAGRAPH.length
        val frame = lead.sumOf { it.length } + ContractPrompts.NO_INTRODUCTION.length + separators
        val body = PersonaTrim.fit(identity, room - frame) ?: return null
        return (lead + body + ContractPrompts.NO_INTRODUCTION).joinToString(PARAGRAPH)
    }

    private fun bare(block: String, room: Int): String? =
        (block + PARAGRAPH + ContractPrompts.NO_INTRODUCTION).takeIf { it.length <= room }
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
 * A chat cut down to the manifest's two bounds over persona (text and closing, [personaChars]), summary and turns together, in the
 * contract's order: the oldest turns go first, then the summary is shortened, then dropped. The persona is never shortened.
 */
private class Fitted(private val personaChars: Int, chat: ChatHandoff, private val manifest: PluginManifest) {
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

    private fun chars() = personaChars + (summary?.length ?: 0) + turns.sumOf { it.text.length }

    private fun tokens() = manifest.context.tokenizer.estimateTokens(chars())

    private fun fits() = tokens() <= manifest.context.maxTokens && withinChars()

    private fun withinChars() = manifest.context.maxChars?.let { chars() <= it } ?: true
}
