package com.letta.mobile.data.voice.alba.handsfree

import kotlin.jvm.JvmInline

/** The id of a wake phrase model, for example `hey_jarvis_v0.1.onnx`; the Android engine resolves it to a model file. */
@JvmInline
value class AlbaWakePhraseId(
    /** The id. */
    val value: String,
)

/** A wake phrase the person can pick, with the sensitivity tuned for its model. */
data class AlbaWakePhrase(
    /** The model's id. */
    val id: AlbaWakePhraseId,
    /** What the person says. */
    val say: String,
    /** The detection threshold tuned for this model on the prototype's fixture matrix (0..1). */
    val threshold: Float,
    /** Whether the model's training data allows commercial use. */
    val commercialUse: Boolean,
)

/** The prototype's wake phrase catalogue (`PHRASES` in `engine.ts`). */
object AlbaWakePhrases {
    /** Every phrase, in the prototype's order; the first is the default. */
    val all: List<AlbaWakePhrase> = listOf(
        phrase("hey_jarvis_v0.1.onnx", "Hey Jarvis", 0.5f, false),
        phrase("hey_mycroft_v0.1.onnx", "Hey Mycroft", 0.5f, false),
        phrase("alexa_v0.1.onnx", "Alexa", 0.5f, false),
        phrase("hey_alba.onnx", "Hey Alba", 0.8f, false),
        phrase("computer_v2.onnx", "Computer / Hey Computer", 0.5f, false),
        phrase("hey_chatterbox.onnx", "Hey Chatterbox", 0.5f, false),
        phrase("mirror_mirror.onnx", "Mirror Mirror", 0.5f, false),
        phrase("r2d2.onnx", "R2-D2", 0.5f, false),
        phrase("alexa_v1.onnx", "Alexa (Apache 2.0 model)", 0.5f, true),
    )

    /** The phrase with [id], or null. */
    fun find(id: AlbaWakePhraseId): AlbaWakePhrase? = all.firstOrNull { it.id == id }

    private fun phrase(file: String, say: String, threshold: Float, commercial: Boolean) =
        AlbaWakePhrase(AlbaWakePhraseId(file), say, threshold, commercial)
}

/**
 * The hands-free tuning, mirroring `DEFAULTS` of the prototype's `engine.ts`. Durations are in
 * milliseconds or seconds as the field says; [validated] forces the values into sane ranges.
 */
data class AlbaHandsFreeSettings(
    /** The wake phrase to listen for. */
    val wakePhrase: AlbaWakePhraseId = AlbaWakePhrases.all.first().id,
    /** The detection threshold, 0..1. */
    val threshold: Float = DEFAULT_THRESHOLD,
    /** Consecutive frames above the threshold that make a wake. */
    val framesAbove: Int = 1,
    /** Audio kept from before the wake, in milliseconds. */
    val prerollMs: Int = DEFAULT_PREROLL_MS,
    /** Silence after speech that ends a capture, in milliseconds. */
    val endSilenceMs: Int = DEFAULT_END_SILENCE_MS,
    /** A capture with no speech ends after this many seconds. */
    val noSpeechS: Int = DEFAULT_NO_SPEECH_S,
    /** A call with no activity ends after this many seconds. */
    val idleEndS: Int = DEFAULT_IDLE_END_S,
    /** After a direct answer the device listens without the wake word for this many seconds (0 turns it off). */
    val followUpS: Int = DEFAULT_FOLLOW_UP_S,
    /** Whether to play short tones. */
    val chime: Boolean = true,
    /** Whether a finished conversation ends the call by itself. */
    val autoEnd: Boolean = true,
    /** How sure the classifier must be before a call ends by itself, 0..1. */
    val autoEndThreshold: Double = DEFAULT_AUTO_END_THRESHOLD,
    /** Whether the capture is streamed to the sidecar while the user is still talking, so a lookup can start early. */
    val speculate: Boolean = true,
) {
    /** These settings with every value forced into its allowed range. */
    fun validated(): AlbaHandsFreeSettings = copy(
        threshold = threshold.coerceIn(0f, 1f),
        framesAbove = framesAbove.coerceAtLeast(1),
        prerollMs = prerollMs.coerceIn(0, MAX_PREROLL_MS),
        endSilenceMs = endSilenceMs.coerceIn(MIN_END_SILENCE_MS, MAX_END_SILENCE_MS),
        noSpeechS = noSpeechS.coerceAtLeast(1),
        idleEndS = idleEndS.coerceAtLeast(1),
        followUpS = followUpS.coerceAtLeast(0),
        autoEndThreshold = autoEndThreshold.coerceIn(0.0, 1.0),
    )

    /** Shared values. */
    companion object {
        private const val DEFAULT_THRESHOLD = 0.5f
        private const val DEFAULT_PREROLL_MS = 350
        private const val DEFAULT_END_SILENCE_MS = 800
        private const val DEFAULT_NO_SPEECH_S = 4
        private const val DEFAULT_IDLE_END_S = 20
        private const val DEFAULT_FOLLOW_UP_S = 5
        private const val DEFAULT_AUTO_END_THRESHOLD = 0.8
        private const val MAX_PREROLL_MS = 3_000
        private const val MIN_END_SILENCE_MS = 200
        private const val MAX_END_SILENCE_MS = 5_000

        /** The prototype's defaults. */
        val Defaults: AlbaHandsFreeSettings = AlbaHandsFreeSettings()
    }
}
