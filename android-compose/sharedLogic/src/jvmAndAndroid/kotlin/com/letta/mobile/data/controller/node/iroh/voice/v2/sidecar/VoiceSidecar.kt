package com.letta.mobile.data.controller.node.iroh.voice.v2.sidecar

import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.TriageReason
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.TriageRoute
import com.letta.mobile.data.voice.audio.PcmChunk
import kotlinx.coroutines.flow.Flow

/** One utterance's audio for server triage: a mono 16-bit WAVE clip. Prints no audio. */
internal class SidecarClip(
    /** The WAVE bytes; never logged or kept past the call. */
    val wav: ByteArray,
) {
    override fun toString(): String = "SidecarClip(bytes=${wav.size})"
}

/** What server triage made of one clip: the words heard and the route. */
internal class SidecarTriage(
    /** The words heard, cleaned of the wake word. The person's words: never log or keep. */
    val transcript: String,
    /** What to do. */
    val route: TriageRoute,
    /** Why, when the sidecar said. */
    val reason: TriageReason?,
) {
    override fun toString(): String = "SidecarTriage(route=$route, reason=$reason, transcriptChars=${transcript.length})"
}

/** What a lookup needs beyond the query: the last exchange, for a follow-up question. Both are the person's words. */
internal class SidecarLookupContext(
    /** The user's recent turns, oldest first. */
    val recentUserTurns: List<String> = emptyList(),
    /** The assistant's last line, if any. */
    val assistantLastLine: String? = null,
) {
    override fun toString(): String = "SidecarLookupContext(turns=${recentUserTurns.size}, hasLastLine=${assistantLastLine != null})"
}

/** A grounded, speakable lookup answer, or the refusal to give one. */
internal sealed interface SidecarLookup {
    /** The answer [text], gated on evidence; speak it as is. */
    class Answer(val text: String, val evidenceCount: Int) : SidecarLookup {
        override fun toString(): String = "Answer(chars=${text.length}, evidence=$evidenceCount)"
    }

    /** No grounded answer: the sidecar's evidence gate refused, or the lookup failed. Say nothing invented. */
    data object Refused : SidecarLookup
}

/**
 * The voice host's stateless engines, reached over the sidecar's HTTP API (server triage of a clip, grounded
 * lookups, text to speech). The host owns identity, the active device and the conversation; this seam owns none
 * of it and keeps no per-device state: every call is self-contained and every failure is a
 * [com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal] with a closed v2 code.
 *
 * Contract: audio and words are never logged or kept; a cancelled call stops its work upstream; an upstream that
 * is down is `voice.upstream_unreachable`, one that answers with a shape this adapter does not know is
 * `voice.upstream_bad_response`, one that is busy with another call is `voice.busy`.
 */
internal interface VoiceSidecar {
    /** Transcribes [clip] and routes it. */
    suspend fun triage(clip: SidecarClip, context: String? = null): SidecarTriage

    /** A grounded answer to [query]. */
    suspend fun lookup(query: String, context: SidecarLookupContext = SidecarLookupContext()): SidecarLookup

    /** [text] spoken, as PCM chunks emitted while it is generated. Collecting sends the request; cancelling the collector cancels it. */
    fun speak(text: String): Flow<PcmChunk>
}
