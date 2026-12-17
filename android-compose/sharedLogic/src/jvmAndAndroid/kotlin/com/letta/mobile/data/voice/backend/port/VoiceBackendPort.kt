package com.letta.mobile.data.voice.backend.port

import com.letta.mobile.data.voice.backend.manifest.PartyIdentity
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.wire.AgentIdentity
import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendErrorCode
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.CallBinding
import com.letta.mobile.data.voice.backend.wire.ContextPayload
import com.letta.mobile.data.voice.backend.wire.PersonaPayload
import com.letta.mobile.data.voice.backend.wire.ToolOffer
import io.ktor.websocket.Frame
import kotlin.jvm.JvmInline
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow

/** The id of a tool call (`tool.call`, `tool.result`): 1 to 128 characters of `[A-Za-z0-9_-]`, dispatched once per call. */
@JvmInline
internal value class ToolCallId(val value: String)

/** The configured name of a backend (for example `personaplex`): how an operator selects it. Never a model or an identity. */
@JvmInline
internal value class BackendName(val value: String)

/**
 * The host relay's only view of a live-voice engine: one plugin speaking Voice Backend Plugin v1. [connect] is the handshake
 * (`hello` and `hello.ack`); the host then assembles the call against the manifest and opens it on the connection.
 */
internal interface VoiceBackendPlugin {
    /** The configured name. */
    val name: BackendName

    /** Runs the handshake; throws [BackendFailure] when the plugin cannot be reached or cannot be used. */
    suspend fun connect(): BackendConnection
}

/** A plugin that answered `hello`: who it is and what it can do, and the one call this connection can open. */
internal interface BackendConnection {
    /** Who answered. */
    val identity: PartyIdentity

    /** The capabilities the call is assembled against. */
    val manifest: PluginManifest

    /**
     * Sends `session.open` for [request] and returns the call. Setup failures the plugin reports (`error`, `ended`) arrive
     * in the call's events; this throws [BackendFailure] only when the request cannot be made of this plugin at all
     * (no common audio format, no persona, a seeded opening it cannot take) and [PreambleRejected] when the call's context
     * may no longer go out at all at the moment it would be sent ([SessionOpen.release], the legacy preamble).
     */
    suspend fun open(request: SessionOpen): BackendCall

    /** Drops the connection without opening a call (a preflight). Idempotent. */
    fun close()
}

/**
 * One call: the host events sent with [send] and the plugin events received as [events], each carrying its `t_ms`. Audio is
 * always base64 in `audio` here: a plugin that places audio in binary frames is converted at its socket. [events] has one
 * collector and ends after `ended`; a socket that drops without one ends it with an `ended` the host synthesizes.
 */
internal interface BackendCall {
    /** The extensions this call negotiated; the host sends no event of any other extension. */
    val extensions: Set<String>

    /**
     * Whether the host may stream a delegated reply to this call as `tool.progress` `phase: "answer"` chunks (contract section
     * 7): the call negotiated `tools` and the plugin's manifest has `tools.answer_progress`. False for every other backend.
     */
    val answerProgress: Boolean get() = false

    /** Everything the plugin sends, in order. */
    val events: Flow<BackendEvent>

    /** Sends one host event; an event the call did not negotiate, and audio before `session.ready`, is dropped. */
    suspend fun send(event: BackendEvent)

    /** Ends the call with an `end` event. Idempotent. */
    suspend fun end(reason: BackendEndReason)

    /** Drops the socket at once without an `end`: the device went away. Idempotent. */
    fun close()
}

/** What the host wants from a call; the negotiation against the manifest completes `session.open`. */
internal class SessionOpen(
    val binding: CallBinding,
    val agent: AgentIdentity,
    /** The call's instructions, written by the host. Null only until the host assembles one; a contract plugin refuses that. */
    val persona: PersonaPayload?,
    val context: ContextPayload?,
    /** The words the agent answers first as if the user had said them (a seeded call); null: it waits for the user. */
    val opening: String?,
    val tools: List<ToolOffer>,
    /** The manifest revision the host budgeted the persona and context against; null: the connection's current one. */
    val budgetedRevision: String? = null,
    /** The silent-context handshake only the legacy adapter reads; every contract plugin ignores it. */
    val legacyPreamble: LegacyPreamble? = null,
    /**
     * How much of [agent], [persona] and [context] may go out, asked at the moment a contract plugin's `session.open` is sent
     * (after its handshake), not when the request was assembled: the chat's release can lapse, and the peer's authorization
     * be withdrawn, while the plugin answers `hello`. Null: all of it. The legacy adapter asks its [legacyPreamble] instead.
     */
    val release: (() -> ContextRelease)? = null,
) {
    override fun toString(): String = "SessionOpen(call=${binding.callId}, seeded=${opening != null}, tools=${tools.size})"
}

/**
 * The legacy adapter's silent-context handshake: [header] is the `X-Baken-Live-Context` value and [enqueue] puts the
 * `baken.live_context.v1` frame on the adapter socket's outgoing channel, returning whether it was queued. Goes away with the
 * legacy adapter.
 */
internal class LegacyPreamble(
    val header: String,
    val enqueue: (SendChannel<Frame>) -> Boolean,
)

/** How much of a call's context may go out at the moment it is sent. */
internal enum class ContextRelease {
    /** The identity and the chat. */
    ALL,

    /** The identity alone (contract section 9): the chat's release lapsed, the peer is still authorized. */
    IDENTITY_ONLY,

    /** Nothing: the peer is no longer authorized for the call, which is refused rather than started without it. */
    NOTHING,
}

/** A backend failed or refused; [code] is the contract's typed code, never free text. */
internal class BackendFailure(val code: BackendErrorCode) : Exception(code.wire)

/**
 * The call's context could not be sent (the legacy preamble could not be queued, or the peer's authorization was withdrawn
 * before a contract plugin's `session.open` went out): the call is refused, not started blind.
 */
internal class PreambleRejected : Exception("The live context could not be sent.")
