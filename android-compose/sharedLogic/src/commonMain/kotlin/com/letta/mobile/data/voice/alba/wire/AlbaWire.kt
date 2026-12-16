package com.letta.mobile.data.voice.alba.wire

/** Paths, query names, limits and close codes of the alba-voice v1 contract. */
object AlbaWire {
    /** The contract's name; the fixtures carry it. */
    const val CONTRACT: String = "alba-voice-v1"

    /** Device ownership. */
    const val LEASE_PATH: String = "/hf/lease"

    /** Speculative capture chunks. */
    const val PARTIAL_PATH: String = "/hf/partial"

    /** One post-wake utterance. */
    const val TRIAGE_PATH: String = "/hf/triage"

    /** Job status; the job id follows. */
    const val JOB_PATH: String = "/hf/job"

    /** Speaks one line. */
    const val TTS_PATH: String = "/hf/tts"

    /** Auto-end classifier for one in-call utterance. */
    const val LIVE_TURN_PATH: String = "/hf/live_turn"

    /** Auto-end counters. */
    const val AUTO_END_PATH: String = "/hf/auto_end"

    /** The duplex call's WebSocket. */
    const val CHAT_PATH: String = "/api/chat"

    /** WebSocket close code: another device owns (or took) the conversation. */
    const val CLOSE_FENCED: Int = 4409

    /** The error text a busy duplex server sends (only the delegate branch does). */
    const val BUSY_TEXT: String = "busy"

    /** The sample rate of every uploaded and downloaded PCM stream. */
    const val SAMPLE_RATE_HZ: Int = 24_000

    /** The duration of one duplex audio frame, in seconds. */
    const val FRAME_SECONDS: Double = 0.08

    /** The lease TTL the server uses, in seconds. */
    const val LEASE_TTL_SECONDS: Int = 20

    /** Longest `wait` the server honours on a job long-poll, in seconds. */
    const val MAX_JOB_WAIT_SECONDS: Int = 30

    /** The query value that opts a call into client delegation. */
    const val DELEGATE_CLIENT: String = "client"

    /** Query names. */
    object Query {
        /** The utterance's request id. */
        const val RID: String = "rid"

        /** The device id of a speech, partial or triage request. */
        const val DEVICE: String = "device"

        /** The lease epoch of a speech, partial or triage request. */
        const val EPOCH: String = "epoch"

        /** `1` selects this device before the turn is claimed. */
        const val TAKEOVER: String = "takeover"

        /** `1` marks the end of a partial chunk as a pause. */
        const val PAUSE: String = "pause"

        /** `0` or `1` overrides speculative lookups for one request. */
        const val SPEC: String = "spec"

        /** Long-poll wait, in seconds. */
        const val WAIT: String = "wait"

        /** The call's device id. */
        const val HF_DEVICE: String = "hf_device"

        /** The call's lease epoch. */
        const val HF_EPOCH: String = "hf_epoch"

        /** The triage request id whose audio seeds the call. */
        const val HF_TURN: String = "hf_turn"

        /** The persona text. */
        const val TEXT_PROMPT: String = "text_prompt"

        /** The voice prompt file name. */
        const val VOICE_PROMPT: String = "voice_prompt"

        /** `client` opts into client delegation. */
        const val DELEGATE: String = "delegate"
    }
}
