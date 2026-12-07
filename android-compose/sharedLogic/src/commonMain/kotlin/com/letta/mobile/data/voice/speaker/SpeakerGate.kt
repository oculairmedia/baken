package com.letta.mobile.data.voice.speaker

import kotlinx.coroutines.CancellationException

/**
 * Decides whether speech heard over the app's own output may interrupt it. Asked only for a proposed
 * barge-in (voice-activity detection already confirmed sustained speech while output was active, after
 * echo rejection), with that speech's audio: 16 kHz mono, pre-roll included. Never asked while the app
 * is silent; ordinary turns do not pass through it.
 */
fun interface BargeInGate {
    /** Whether [samples] may interrupt the output. */
    suspend fun admits(samples: ShortArray): Boolean
}

/**
 * Admits only the enrolled person's voice: the speech's embedding must reach [threshold] cosine
 * similarity with the enrollment [template]. Too little audio to judge is refused (keep speaking; a
 * press still interrupts). A verifier that fails admits, so a broken model falls back to plain
 * voice-activity barge-in instead of locking the person out. Scores and audio are never logged.
 */
class SpeakerGate(
    private val verifier: suspend () -> SpeakerVerifier?,
    private val template: SpeakerTemplate,
    private val threshold: Float,
    private val onVerdict: (SpeakerVerdict) -> Unit = {},
) : BargeInGate {
    override suspend fun admits(samples: ShortArray): Boolean = verdict(samples) != SpeakerVerdict.OTHER

    internal suspend fun verdict(samples: ShortArray): SpeakerVerdict {
        val verdict = judge(samples)
        onVerdict(verdict)
        return verdict
    }

    /** Defaults. */
    companion object {
        /**
         * Chosen on held-out LibriSpeech test-clean speakers (40 voices, 1 s windows with pre-roll, mean of
         * four 3 s enrollment utterances): about 1-2% of other voices and 1% of two-voice TV-like mixes
         * pass, and 2-5% of the enrolled person's clean speech (more under loud residual echo) is refused.
         */
        const val DEFAULT_THRESHOLD: Float = 0.32f
    }

    private suspend fun judge(samples: ShortArray): SpeakerVerdict = try {
        val opened = verifier()
        when {
            opened == null || opened.modelId != template.modelId -> SpeakerVerdict.UNAVAILABLE
            else -> {
                val embedding = opened.embed(samples)
                if (embedding != null && embedding.similarity(template.embedding) >= threshold) {
                    SpeakerVerdict.ENROLLED
                } else {
                    SpeakerVerdict.OTHER
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (expectedFailure: Exception) {
        SpeakerVerdict.UNAVAILABLE
    }
}

/** What a [SpeakerGate] decided, for telemetry; never carries the score. */
enum class SpeakerVerdict {
    /** The enrolled person: the barge-in goes ahead. */
    ENROLLED,

    /** Someone or something else (another voice, a TV, noise), or too little to tell: the output carries on. */
    OTHER,

    /** No verifier could run; the barge-in goes ahead as without enrollment. */
    UNAVAILABLE,
}

/** An enrolled voice: the normalised mean embedding of the enrollment utterances, and the model it belongs to. */
class SpeakerTemplate(
    /** The model the embedding came from. */
    val modelId: String,
    /** The reference embedding. */
    val embedding: SpeakerEmbedding,
) {
    override fun toString(): String = "SpeakerTemplate(model=$modelId)"
}
