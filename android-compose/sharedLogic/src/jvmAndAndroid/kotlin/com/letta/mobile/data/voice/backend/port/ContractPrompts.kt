package com.letta.mobile.data.voice.backend.port

import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.wire.ContextPayload
import com.letta.mobile.data.voice.backend.wire.ContextTurn
import com.letta.mobile.data.voice.backend.wire.PersonaPayload

/** The chat a call may be told about: a [summary] of the older turns and the [turns] quoted verbatim, oldest first. */
internal class ChatHandoff(val summary: String?, val turns: List<ContextTurn>)

/** What a contract plugin is told in `session.open`: the call's [persona], its [context] when the chat may go out, the [agentName]. */
internal class ContractPrompt(
    val persona: PersonaPayload,
    val context: ContextPayload?,
    /** The agent's display name, for the plugin to answer "who am I talking to?"; never a reason to introduce itself. */
    val agentName: String?,
)

/**
 * Writes the persona and context of a contract plugin's `session.open` (voice-backend-plugin-v1 sections 8 and 9) from the
 * identity and chat the host prepared for the call. Nothing here names a backend or an identity of its own: the agent's name and
 * persona line come from the agent, and the size is the plugin manifest's.
 */
internal object ContractPrompts {
    /** The sentence that makes the voice the agent without announcing it; part of the identity, never of a style. */
    const val NO_INTRODUCTION = "Don't introduce yourself or say your name unless asked."

    private const val NEUTRAL =
        "You are the voice of the user's own assistant, speaking with the user by voice. Speak naturally and briefly."
    private const val SENTENCE_END = ".!?\u3002\uff01\uff1f"

    /**
     * Persona text for the agent called [agentName] with the one-line [personaLine]; without a name, the neutral voice of the
     * user's own assistant. Either way it carries [NO_INTRODUCTION] and `introduce_by_name` false.
     */
    fun persona(agentName: String?, personaLine: String?): PersonaPayload {
        val who = agentName?.let { "You are $it, speaking with the user by voice." } ?: NEUTRAL
        val text = listOfNotNull(who, personaLine?.let(::sentence), NO_INTRODUCTION).joinToString(" ")
        return PersonaPayload(text, introduceByName = false)
    }

    /**
     * The prompt for an agent called [agentName] with [personaLine], and the [chat] fitted to [manifest] (no chat without a
     * manifest to size it by).
     */
    fun assemble(agentName: String?, personaLine: String?, chat: ChatHandoff?, manifest: PluginManifest?): ContractPrompt {
        val persona = persona(agentName, personaLine)
        val context = if (chat == null || manifest == null) null else Fitted(persona.text, chat, manifest).payload()
        return ContractPrompt(persona, context, agentName)
    }

    private fun sentence(line: String) = if (line.last() in SENTENCE_END) line else "$line."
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
