package com.letta.mobile.data.voice.alba.live

import com.letta.mobile.data.voice.alba.AlbaFallbackReason
import com.letta.mobile.data.voice.alba.frame.HelperEvent
import com.letta.mobile.data.voice.alba.frame.SeedEvent
import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.AlbaWire
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.TriageRid
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How the call's first utterance reaches the model. */
sealed interface SeedMode {
    /** A manual call: nothing to carry over; the mic opens at the handshake. */
    data object None : SeedMode

    /**
     * The server holds the triage utterance (`hf_turn`). The mic opens on a successful seed event;
     * on a failed one (or none within the seed wait) [replay] is encoded and sent in real time and
     * the mic opens once the model has answered as much audio as was replayed.
     */
    class Prefill(
        /** The triage request id whose audio the server holds. */
        val rid: TriageRid,
        /** The utterance as 24 kHz mono PCM, kept for a failed seed; null when it cannot be replayed. */
        val replay: ShortArray?,
    ) : SeedMode {
        override fun toString(): String = "Prefill(rid=$rid, replay=${replay != null})"
    }

    /** The server cannot seed (older build): replay [pcm] in real time at the handshake. */
    class Replay(
        /** The utterance as 24 kHz mono PCM. */
        val pcm: ShortArray,
    ) : SeedMode {
        override fun toString(): String = "Replay(samples=${pcm.size})"
    }
}

/** What opens a call. */
data class CallRequest(
    /** This device. */
    val device: AlbaDeviceId,
    /** The lease epoch the call runs under. */
    val epoch: LeaseEpoch,
    /** The persona, at most about 1,600 characters; never empty (empty means no persona on the server). */
    val persona: AlbaText,
    /** How the first utterance arrives. */
    val seed: SeedMode = SeedMode.None,
    /** The voice prompt file. */
    val voicePrompt: String = "alba.wav",
    /** Opt into client delegation (`delegate=client`). */
    val delegateToClient: Boolean = false,
) {
    init {
        require(persona.value.isNotBlank()) { "A call needs a persona" }
    }

    /** The WebSocket query: the model's sampling knobs, the persona and the sidecar's `hf_*` names. */
    fun toQuery(): List<Pair<String, String>> = buildList {
        addAll(SAMPLING)
        add(AlbaWire.Query.TEXT_PROMPT to persona.value)
        add(AlbaWire.Query.VOICE_PROMPT to voicePrompt)
        (seed as? SeedMode.Prefill)?.let { add(AlbaWire.Query.HF_TURN to it.rid.value) }
        add(AlbaWire.Query.HF_DEVICE to device.value)
        add(AlbaWire.Query.HF_EPOCH to epoch.value.toString())
        if (delegateToClient) add(AlbaWire.Query.DELEGATE to AlbaWire.DELEGATE_CLIENT)
    }

    private companion object {
        val SAMPLING = listOf(
            "text_temperature" to "0.7",
            "text_topk" to "25",
            "audio_temperature" to "0.8",
            "audio_topk" to "250",
            "pad_mult" to "0",
            "repetition_penalty_context" to "64",
            "repetition_penalty" to "1.0",
        )
    }
}

/** Timings of a call session. */
data class CallConfig(
    /** Longest wait for the handshake after opening the socket (a busy server may queue the call). */
    val handshakeTimeout: Duration = 15.seconds,
    /** How long after the handshake the seed event is awaited before replaying. */
    val seedWait: Duration = 2.seconds,
    /** Longest wait, after the handshake, for the mic gate to open. */
    val gateTimeout: Duration = 15.seconds,
    /** How often the ack loop checks whether an acknowledgment is due. */
    val ackPoll: Duration = 25.milliseconds,
    /** Most mic audio kept while the gate is closed, in seconds. */
    val maxQueuedMicSeconds: Int = 12,
)

/** Why a call is over. */
enum class CallEndCause {
    /** [AlbaCallSession.end] was called. */
    LOCAL_END,

    /** The server closed the socket after the handshake. */
    SERVER_CLOSED,

    /** The socket was closed with 4409: another device owns the conversation. */
    FENCED,

    /** The socket failed or closed before the handshake. */
    FAILED_BEFORE_HANDSHAKE,

    /** No handshake within [CallConfig.handshakeTimeout]. */
    HANDSHAKE_TIMEOUT,

    /** The server answered `busy`. */
    BUSY,
}

/** How a call ended. */
data class CallEnd(
    /** Why. */
    val cause: CallEndCause,
    /** The close code the socket ended with, when it had one. */
    val closeCode: Int? = null,
) {
    /** The fallback signal this ending implies for the app (requirement R2), or null when none. */
    val fallback: AlbaFallbackReason?
        get() = when (cause) {
            CallEndCause.FAILED_BEFORE_HANDSHAKE -> AlbaFallbackReason.CALL_FAILED_BEFORE_HANDSHAKE
            CallEndCause.HANDSHAKE_TIMEOUT -> AlbaFallbackReason.HANDSHAKE_TIMEOUT
            CallEndCause.FENCED -> AlbaFallbackReason.CALL_FENCED
            CallEndCause.BUSY -> AlbaFallbackReason.CALL_BUSY
            CallEndCause.LOCAL_END, CallEndCause.SERVER_CLOSED -> null
        }
}

/** Where the call is. */
sealed interface CallPhase {
    /** Not started. */
    data object Idle : CallPhase

    /** The socket is open (or opening) and the handshake has not arrived. */
    data object Connecting : CallPhase

    /** The handshake arrived; audio flows. */
    data object Live : CallPhase

    /** The call is over. */
    data class Ended(
        /** How. */
        val end: CallEnd,
    ) : CallPhase
}

/** What a call reports to the UI besides its phase. */
sealed interface CallEvent {
    /** A piece of what Alba is saying, for captions. */
    data class Text(
        /** The piece. */
        val text: AlbaText,
    ) : CallEvent

    /** A helper chip update. Only [com.letta.mobile.data.voice.alba.frame.HelperWhat.PLAYED] means the user heard it. */
    data class Helper(
        /** The event. */
        val event: HelperEvent,
    ) : CallEvent

    /** The server's answer to the seed. */
    data class Seed(
        /** The event. */
        val event: SeedEvent,
    ) : CallEvent

    /** The mic gate opened: the microphone now streams to the model. */
    data object MicOpen : CallEvent

    /** A server error message other than `busy`. */
    data class ServerError(
        /** The text. */
        val message: String,
    ) : CallEvent
}
