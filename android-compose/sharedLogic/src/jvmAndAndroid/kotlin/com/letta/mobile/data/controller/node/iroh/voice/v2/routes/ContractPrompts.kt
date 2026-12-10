package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.LiveMeta
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.NAME_CHARS
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.PERSONA_CHARS
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.port.BackendFailure
import com.letta.mobile.data.voice.backend.registry.ActiveVoiceBackend
import com.letta.mobile.data.voice.backend.wire.ContextPayload
import com.letta.mobile.data.voice.backend.wire.ContextTurn
import com.letta.mobile.data.voice.backend.wire.PersonaPayload
import com.letta.mobile.data.voice.backend.wire.TurnRole
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr

/** What one call's handoff is sized against: the contract plugin's [manifest] (null: legacy or unread) and the [budget]. */
internal class HandoffSizing(val manifest: PluginManifest?, val budget: HandoffBudget?)

/** What a contract plugin is told in `session.open`: the call's [persona] and, when the chat may go out, its [context]. */
internal class ContractPrompt(
    val persona: PersonaPayload,
    val context: ContextPayload?,
    /** The agent's display name, for the plugin to answer "who am I talking to?"; never a reason to introduce itself. */
    val agentName: String?,
)

/**
 * Writes the persona and context of a contract plugin's `session.open` (voice-backend-plugin-v1 sections 8 and 9) from the
 * identity and handoff the host prepared for the call. The legacy adapter is told the same things by its preamble instead.
 * Nothing here names a backend: the size is the manifest's.
 */
internal object ContractPrompts {
    /** The sentence that makes the voice the agent without announcing it; part of the identity, never of a style. */
    const val NO_INTRODUCTION = "Don't introduce yourself or say your name unless asked."

    private const val NEUTRAL =
        "You are the voice of the user's own assistant, speaking with the user by voice. Speak naturally and briefly."
    private const val SENTENCE_END = ".!?\u3002\uff01\uff1f"

    /** Persona text for [meta]: who the voice is when the agent has a name, else the neutral voice of the user's assistant. */
    fun persona(meta: LiveMeta?): PersonaPayload {
        val who = meta?.agentName?.let { "You are $it, speaking with the user by voice." } ?: NEUTRAL
        val text = listOfNotNull(who, meta?.persona?.let(::sentence), NO_INTRODUCTION).joinToString(" ")
        return PersonaPayload(text, introduceByName = false)
    }

    private fun sentence(line: String) = if (line.last() in SENTENCE_END) line else "$line."

    /** The longest persona the host can write: what the handoff is sized around before the agent's identity has been read. */
    private val longest: String = persona(LiveMeta("x".repeat(NAME_CHARS), "x".repeat(PERSONA_CHARS))).text

    /**
     * The handoff budget the [manifest]'s `context.max_tokens` leaves after the longest persona, by the manifest's own tokenizer
     * hint (section 8), capped at the largest handoff the composer sizes; null when it leaves none (a configuration error).
     * [Fitted] then holds the assembled text to both of the manifest's bounds.
     */
    fun budget(manifest: PluginManifest): HandoffBudget? {
        val reserve = manifest.context.tokenizer.estimateTokens(longest.length)
        val ceiling = HandoffBudget.RANGE.endInclusive.count + reserve
        return HandoffBudget.netOfPersona(minOf(manifest.context.maxTokens, ceiling), reserve)
    }

    /**
     * What [call]'s handoff is sized against: the host's [configured] budget for the legacy adapter, else the active plugin's
     * manifest less the persona. No budget (the manifest could not be read, or leaves no room) costs the chat, never the identity.
     */
    suspend fun sizing(backend: ActiveVoiceBackend, configured: HandoffBudget, call: VoiceCallId): HandoffSizing {
        if (backend.isLegacyRealtime) return HandoffSizing(null, configured)
        val manifest = try {
            backend.manifest()
        } catch (failure: BackendFailure) {
            Telemetry.event(
                "VoiceLiveRoutes", "live.context.manifestUnavailable", "callId" attr call.value, "code" attr failure.code.wire,
                level = Telemetry.Level.WARN,
            )
            return HandoffSizing(null, null)
        }
        return HandoffSizing(manifest, budget(manifest))
    }

    /**
     * The prompt for [context], with the chat fitted to [manifest] (null: not read, so no chat goes). The chat goes only
     * while it may still be released (authorized and fresh); identity does not go stale. Null when the call may no longer be
     * told anything (authorization was revoked).
     */
    fun assemble(context: LiveContext?, manifest: PluginManifest?): ContractPrompt? {
        val meta = context?.content?.meta?.takeIf { it.hasIdentity }
        val withChat = context?.canRelease() == true
        if (context != null && !withChat && !context.stillAuthorized()) return null
        val persona = persona(meta)
        val handoff = context?.content?.handoff?.takeIf { withChat && manifest != null }
        val payload = handoff?.let { Fitted(persona.text, it, checkNotNull(manifest)).payload() }
        return ContractPrompt(persona, payload, meta?.agentName)
    }
}

/** A handoff cut down to the manifest's two bounds in the contract's order: oldest turns first, then the summary. */
private class Fitted(private val persona: String, handoff: LiveHandoff, private val manifest: PluginManifest) {
    private val original = handoff.summary
    private var summary = original
    private var turns = handoff.evidence?.lines().orEmpty().mapNotNull(::turn)

    fun payload(): ContextPayload? {
        while (!fits() && turns.isNotEmpty()) turns = turns.drop(1)
        var limit = original?.let(Tokens::of)?.count ?: 0
        while (!fits() && summary != null) {
            limit /= 2
            summary = if (limit < 1) null else original?.clipHead(Tokens(limit))?.takeIf { it.isNotEmpty() }
        }
        if (summary == null && turns.isEmpty()) return null
        return ContextPayload(summary, turns, manifest.context.tokenizer.estimateTokens(chars()))
    }

    private fun chars() = persona.length + (summary?.length ?: 0) + turns.sumOf { it.text.length }

    private fun fits(): Boolean {
        val budget = manifest.context
        return budget.tokenizer.estimateTokens(chars()) <= budget.maxTokens && (budget.maxChars == null || chars() <= budget.maxChars)
    }

    private fun turn(line: String): ContextTurn? = ROLES.firstNotNullOfOrNull { (role, label) ->
        line.takeIf { it.startsWith("$label: ") }?.let { ContextTurn(role, it.removePrefix("$label: ")) }
    }

    private companion object {
        val ROLES = listOf(TurnRole.USER to TranscriptRole.User.label, TurnRole.ASSISTANT to TranscriptRole.Assistant.label)
    }
}
