package com.letta.mobile.data.voice.host.client

import com.letta.mobile.data.voice.EscalationReason
import com.letta.mobile.data.voice.FollowUp
import com.letta.mobile.data.voice.VoiceActionDecision
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceTurnId
import com.letta.mobile.data.voice.audio.AudioClip
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.endpoint.SpeechSpeed
import com.letta.mobile.data.voice.engine.VoiceCancelOutcome
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.tone.ToneCue
import kotlinx.coroutines.flow.Flow
import kotlin.jvm.JvmInline

/**
 * The host's id for the agent a voice conversation belongs to. The client carries it as given (from
 * the open chat) and never interprets it.
 */
@JvmInline
value class VoiceAgentId(
    /** The id. */
    val value: String,
)

/**
 * The id of the wake model that fired (a catalog entry's model id), sent so the host can resolve the
 * agent the phrase belongs to. The host owns that mapping; the client never knows the agent.
 */
@JvmInline
value class WakeModelId(
    /** The catalog's model id. */
    val value: String,
)

/**
 * The words one finished turn said, handed to the host for triage. The host binds the conversation,
 * creates the turn in its journal and decides who answers; the client sends no persona, device or
 * session numbers. Its [toString] carries no words.
 */
data class TriageRequest(
    /** What the person said, as the device recognised it. */
    val text: VoiceText,
    /** The agent the open conversation belongs to, when the client knows it; null lets the host choose. */
    val agent: VoiceAgentId? = null,
    /** The wake model that started this conversation, when it was started by a wake phrase. */
    val wake: WakeModelId? = null,
)

/** The host's first answer to a [TriageRequest]. */
sealed interface TriageReply {
    /** The host decided from the words alone. */
    data class Triaged(
        /** The decision. */
        val result: TriageResult,
    ) : TriageReply

    /**
     * The words were not enough: the host asks for the audio of [turn] (sent with
     * [HostTriageLink.supplyAudio]); audio never leaves the device unless the host asks.
     */
    data class AudioRequested(
        /** The turn the audio is for. */
        val turn: VoiceTurnId,
    ) : TriageReply
}

/** The host's typed triage of one turn. Every result names the host turn it opened. */
sealed interface TriageResult {
    /** The turn the host created in the conversation's journal. */
    val turn: VoiceTurnId

    /** What the ear should decide about listening once the answer is spoken. */
    val followUp: FollowUp

    /** The conversation's agent answers; the reply streams from [HostReplyLink.reply], after the optional [ack]. */
    data class Respond(
        override val turn: VoiceTurnId,
        /** A short acknowledgement to speak at once; null for none. */
        val ack: VoiceText? = null,
        override val followUp: FollowUp = FollowUp.LOOP_MODE,
    ) : TriageResult

    /** The host answered the person itself ([reply]); there is nothing to stream. */
    data class Answered(
        override val turn: VoiceTurnId,
        /** The answer, spoken as it is. */
        val reply: VoiceText,
        override val followUp: FollowUp = FollowUp.LOOP_MODE,
    ) : TriageResult

    /** The host started a structured [action] for the person; its progress streams like a reply. */
    data class Act(
        override val turn: VoiceTurnId,
        /** What the host is doing. */
        val action: VoiceActionDecision,
        /** A short acknowledgement to speak at once; null for none. */
        val ack: VoiceText? = null,
        override val followUp: FollowUp = FollowUp.LOOP_MODE,
    ) : TriageResult

    /** The host asks to move the conversation onto a call. */
    data class Escalate(
        override val turn: VoiceTurnId,
        /** Why. */
        val reason: EscalationReason,
        /** A short line to speak before the call opens; null for none. */
        val ack: VoiceText? = null,
        override val followUp: FollowUp = FollowUp.END,
    ) : TriageResult

    /** The words were not meant for the agent (noise, a stray sound); nothing is answered. */
    data class Dismissed(
        override val turn: VoiceTurnId,
    ) : TriageResult {
        override val followUp: FollowUp get() = FollowUp.LOOP_MODE
    }
}

/** What the host's reply stream reports for one turn. */
sealed interface HostReplyEvent {
    /** More reply text. */
    data class Text(
        /** The new words. */
        val delta: VoiceText,
    ) : HostReplyEvent

    /** The current part of the reply is complete. */
    data object PartEnded : HostReplyEvent

    /** Nothing more now; the rest arrives later on the same stream. */
    data object AwaitingLateReply : HostReplyEvent

    /** The host asks to move the conversation onto a call. */
    data class Escalate(
        /** Why. */
        val reason: EscalationReason,
    ) : HostReplyEvent

    /** The reply is complete. */
    data object Completed : HostReplyEvent

    /** The reply failed on the host. */
    data class Failed(
        /** Why. */
        val code: HostVoiceErrorCode,
    ) : HostReplyEvent
}

/**
 * One segment to be spoken in the host's voice. The host reads the speaking agent's voice itself;
 * the client names only the agent and, for a reply, the [turn].
 */
data class HostSpeechRequest(
    /** The words; never logged. */
    val text: VoiceText,
    /** The reply's tone cue; null for none. */
    val tone: ToneCue? = null,
    /** The speaking agent, when the client knows it. */
    val agent: VoiceAgentId? = null,
    /** The host turn this segment belongs to, when it belongs to one. */
    val turn: VoiceTurnId? = null,
    /** The speed asked for. */
    val speed: SpeechSpeed = SpeechSpeed.Normal,
)

/**
 * Triage over the host: text first, audio only when the host asks. Failures are
 * [com.letta.mobile.data.voice.host.HostVoiceException]s.
 */
interface HostTriageLink {
    /** Sends [request]'s words; the host decides, or asks for the turn's audio. */
    suspend fun triage(request: TriageRequest): TriageReply

    /**
     * Answers an [TriageReply.AudioRequested] for [turn] with [audio], or null when this device has
     * none to give (its recogniser owns the microphone): the host then decides from the words alone.
     */
    suspend fun supplyAudio(turn: VoiceTurnId, audio: AudioClip?): TriageResult
}

/** The host's streamed reply for a turn, and stopping it. */
interface HostReplyLink {
    /**
     * [turn]'s reply as the host streams it. Cold: collecting opens the stream, cancelling the
     * collection closes it. Failures are [com.letta.mobile.data.voice.host.HostVoiceException]s.
     */
    fun reply(turn: VoiceTurnId): Flow<HostReplyEvent>

    /** Asks the host to stop [turn]'s reply, suspending until it has stopped or was already over. */
    suspend fun cancel(turn: VoiceTurnId): VoiceCancelOutcome
}

/** Speech the host streams back as PCM. */
interface HostSpeechLink {
    /**
     * [request] as 16-bit PCM emitted while the host synthesises it. Collecting sends the request;
     * cancelling the collection cancels it on the host. Failures are
     * [com.letta.mobile.data.voice.host.HostVoiceException]s.
     */
    fun speech(request: HostSpeechRequest): Flow<PcmChunk>
}

/**
 * Everything the hands-free pipeline asks of the host: triage, the streamed reply and speech. The
 * transport behind it (an `admin_rpc` capability over the host connection, or a direct link for an
 * alpha) is swappable; no address, device number or epoch appears in these types.
 */
interface VoiceTurnLink : HostTriageLink, HostReplyLink, HostSpeechLink
