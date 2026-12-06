package com.letta.mobile.data.voice.speaker

import com.letta.mobile.data.voice.audio.pcm.PcmLevels
import kotlin.math.abs

/** Why an enrollment utterance was not used; the person is asked to say it again. */
enum class EnrollmentProblem {
    /** Too little voice was heard (under a second), or nothing that sounded like speech. */
    TOO_SHORT,

    /** The voice was too quiet to judge. */
    TOO_QUIET,

    /** The microphone clipped: speak a little further away or more softly. */
    TOO_LOUD,

    /** It did not sound like the same voice as the earlier utterances (another speaker, or loud noise). */
    INCONSISTENT,
}

/** What happened to one enrollment utterance. */
sealed interface EnrollmentStep {
    /** Kept; [accepted] utterances are kept so far, and the enrollment can finish once [complete]. */
    data class Accepted(
        /** Utterances kept so far. */
        val accepted: Int,
        /** Whether there are enough to finish. */
        val complete: Boolean,
    ) : EnrollmentStep

    /** Not kept, because of [problem]. */
    data class Rejected(
        /** Why. */
        val problem: EnrollmentProblem,
    ) : EnrollmentStep
}

/**
 * One enrollment: the person reads [SpeakerEnrollment.MIN_UTTERANCES] to [SpeakerEnrollment.MAX_UTTERANCES]
 * prompted, varied sentences in a quiet room. Each utterance is checked (enough voice, not too quiet, not
 * clipped, the same voice as the others), embedded, and its audio wiped at once; only the embeddings are kept,
 * in memory, until [finish] turns them into one normalised mean [SpeakerTemplate]. Nothing is enrolled
 * automatically from wake phrases or conversations.
 */
class SpeakerEnrollment(private val verifier: SpeakerVerifier) {
    private val embeddings = mutableListOf<SpeakerEmbedding>()

    /** Utterances kept so far. */
    val accepted: Int get() = embeddings.size

    /** Whether enough utterances are kept to [finish]. */
    val complete: Boolean get() = embeddings.size >= MIN_UTTERANCES

    /** Checks and embeds one utterance ([samples], 16 kHz mono); the samples are zeroed whatever happens. */
    suspend fun add(samples: ShortArray): EnrollmentStep = try {
        check(embeddings.size < MAX_UTTERANCES) { "Enrollment already has its utterances" }
        quality(samples)?.let { EnrollmentStep.Rejected(it) } ?: keep(samples)
    } finally {
        samples.fill(0)
    }

    private suspend fun keep(samples: ShortArray): EnrollmentStep {
        val embedding = verifier.embed(samples) ?: return EnrollmentStep.Rejected(EnrollmentProblem.TOO_SHORT)
        val reference = SpeakerEmbedding.mean(embeddings)
        if (reference != null && embedding.similarity(reference) < CONSISTENCY) {
            return EnrollmentStep.Rejected(EnrollmentProblem.INCONSISTENT)
        }
        embeddings += embedding
        return EnrollmentStep.Accepted(embeddings.size, complete)
    }

    /** The template, once [complete]; null before. The kept embeddings are forgotten either way. */
    fun finish(): SpeakerTemplate? {
        val mean = if (complete) SpeakerEmbedding.mean(embeddings) else null
        embeddings.forEach { it.values.fill(0f) }
        embeddings.clear()
        return mean?.let { SpeakerTemplate(verifier.modelId, it) }
    }

    /** Limits and quality bars. */
    companion object {
        /** Utterances needed. */
        const val MIN_UTTERANCES: Int = 3

        /** Utterances accepted at most. */
        const val MAX_UTTERANCES: Int = 5

        /** Voiced audio an utterance needs. */
        const val MIN_VOICED_MS: Int = 1_000

        /** Below this the loudest voiced stretch is too quiet (dBFS). */
        const val MIN_PEAK_DB: Double = -40.0

        /** A hop this loud or louder counts as voice (dBFS). */
        const val VOICED_DB: Double = -45.0

        /** More than this share of samples at full scale is clipping. */
        const val MAX_CLIPPED: Double = 0.005

        /** An utterance this unlike the earlier ones is another voice. */
        const val CONSISTENCY: Float = 0.3f

        private const val HOP = 256
        private const val CLIP = 32_000

        /** The problem with [samples] as an enrollment utterance, or null when it is usable. */
        fun quality(samples: ShortArray): EnrollmentProblem? {
            val clipped = samples.count { abs(it.toInt()) >= CLIP }
            if (samples.isNotEmpty() && clipped.toDouble() / samples.size > MAX_CLIPPED) return EnrollmentProblem.TOO_LOUD
            var voiced = 0
            var peak = Double.NEGATIVE_INFINITY
            for (start in 0..samples.size - HOP step HOP) {
                val level = PcmLevels.dbfs(samples.copyOfRange(start, start + HOP))
                peak = maxOf(peak, level)
                if (level >= VOICED_DB) voiced += HOP
            }
            return when {
                peak < MIN_PEAK_DB -> EnrollmentProblem.TOO_QUIET
                voiced * 1_000L / SpeakerFeatures.SAMPLE_RATE_HZ < MIN_VOICED_MS -> EnrollmentProblem.TOO_SHORT
                else -> null
            }
        }
    }
}
