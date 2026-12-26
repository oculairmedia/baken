package ca.oculair.baken.data.voice.wake.openwakeword

import ca.oculair.baken.data.voice.VoiceWakeWordSettings
import ca.oculair.baken.data.voice.WakeLanguage
import ca.oculair.baken.data.voice.WakePhrase
import ca.oculair.baken.data.voice.WakeWordEngineId
import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.SamplePosition
import ca.oculair.baken.data.voice.wake.DetectionConfidence
import ca.oculair.baken.data.voice.wake.PhraseOutcome
import ca.oculair.baken.data.voice.wake.PhraseRejection
import ca.oculair.baken.data.voice.wake.WakePhraseKind
import ca.oculair.baken.data.voice.wake.WakeWordEngine
import ca.oculair.baken.data.voice.wake.WakeWordEngineDescriptor
import ca.oculair.baken.data.voice.wake.WakeWordHit
import ca.oculair.baken.data.voice.wake.WakeWordOpenFailure
import ca.oculair.baken.data.voice.wake.WakeWordSession
import ca.oculair.baken.data.voice.wake.WakeWordSessionResult
import ca.oculair.baken.data.voice.wake.assets.ReadyWakeWordAssets
import kotlinx.coroutines.CancellationException

/**
 * Platform inference: one shared mel/embedding front end and one small classifier per wake model.
 * Input and output arrays use ONNX row-major order.
 */
interface OpenWakeWordInference {
    /** Produces flattened 32-bin mel rows from 1760 signed PCM samples. */
    fun mel(samples: FloatArray): FloatArray
    /** Produces one 96-value embedding from 76 flattened 32-bin mel rows. */
    fun embedding(mel: FloatArray): FloatArray
    /** Scores 16 flattened 96-value embeddings with the classifier at [classifier], the index of its model. */
    fun score(classifier: Int, embeddings: FloatArray): Float
    /** Releases platform inference resources. */
    fun close()
}

/** Loads verified in-memory model bytes on a platform. */
fun interface OpenWakeWordInferenceFactory {
    /** Opens the shared mel and embedding sessions and one classifier session per entry of [classifiers], in order. */
    fun open(mel: ByteArray, embedding: ByteArray, classifiers: List<ByteArray>): OpenWakeWordInference
}

/** Inference factory for platforms without an ONNX Runtime adapter. */
internal object UnavailableOpenWakeWordInferenceFactory : OpenWakeWordInferenceFactory {
    override fun open(mel: ByteArray, embedding: ByteArray, classifiers: List<ByteArray>): OpenWakeWordInference =
        throw UnsupportedOperationException("openWakeWord unavailable")
}

/**
 * Fixed-model wake engine over the host [models] it may arm; instantiate a new engine when that set
 * changes. A session loads one classifier per model, then arms up to [MAX_PHRASES] of them through
 * `setPhrases`, identified by [WakePhrase.modelId]. The mel and embedding front end runs once per
 * frame however many phrases are armed; only the small classifiers scale with the phrase count.
 * Once warmed up, each frame yields at most one hit: the armed phrase whose raw score clears its own
 * threshold by the widest margin (all armed phrases when none clears it). The hit carries the raw
 * score; the listener alone applies sensitivity and cooldown gates.
 */
internal class OpenWakeWordEngine(
    models: List<OpenWakeWordPhrase>,
    private val inferenceFactory: OpenWakeWordInferenceFactory,
) : WakeWordEngine {
    private val models: List<OpenWakeWordPhrase> = models.toList()

    init {
        require(this.models.isNotEmpty()) { "At least one wake model is required" }
        require(this.models.map { it.modelId }.toSet().size == this.models.size) { "Duplicate wake model id" }
    }

    /** Limits shared with callers that arm phrases. */
    companion object {
        /**
         * The most phrases armed at once; later ones are rejected with [PhraseRejection.TOO_MANY]. The same
         * bound as the person's settings ([VoiceWakeWordSettings.MAX_PHRASES]), so what they can configure the
         * engine can arm.
         */
        const val MAX_PHRASES: Int = VoiceWakeWordSettings.MAX_PHRASES
    }

    override val descriptor: WakeWordEngineDescriptor = WakeWordEngineDescriptor(
        id = WakeWordEngineId("openwakeword"),
        phraseKinds = setOf(WakePhraseKind.FIXED_SET),
        languages = setOf(WakeLanguage.English),
        maxPhrases = MAX_PHRASES,
        format = AudioFrameFormat(sampleRateHz = SAMPLE_RATE, frameSamples = FRAME),
        requiredAssets = listOf(OpenWakeWordSharedModels.mel, OpenWakeWordSharedModels.embedding) + this.models.map { it.asset },
    )

    private suspend fun readModelBytes(assets: ReadyWakeWordAssets): ModelBytes = ModelBytes(
        assets.handle(OpenWakeWordSharedModels.mel.id)!!.bytes(),
        assets.handle(OpenWakeWordSharedModels.embedding.id)!!.bytes(),
        models.map { assets.handle(it.asset.id)!!.bytes() },
    )

    override suspend fun open(assets: ReadyWakeWordAssets): WakeWordSessionResult {
        if (!assets.covers(descriptor.requiredAssets)) return WakeWordSessionResult.Failed(WakeWordOpenFailure.ASSET_MISSING)
        val bytes = try {
            readModelBytes(assets)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A handle re-verifies its pinned size and digest on every read; any read failure
            // means a provisioned asset is not usable.
            return WakeWordSessionResult.Failed(WakeWordOpenFailure.ASSET_CORRUPT)
        }
        return try {
            WakeWordSessionResult.Opened(Session(models, inferenceFactory.open(bytes.mel, bytes.embedding, bytes.classifiers)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: UnsupportedOperationException) {
            WakeWordSessionResult.Failed(WakeWordOpenFailure.UNSUPPORTED_PLATFORM)
        } catch (_: Exception) {
            WakeWordSessionResult.Failed(WakeWordOpenFailure.ENGINE_FAILED)
        }
    }
}

private class ModelBytes(val mel: ByteArray, val embedding: ByteArray, val classifiers: List<ByteArray>)

private const val SAMPLE_RATE = 16_000
private const val FRAME = 1_280
private const val MEL_PAD = 480
private const val MEL_ROWS = 76
private const val MEL_BINS = 32
private const val EMB_ROWS = 16
private const val EMB_SIZE = 96

private class Session(
    private val models: List<OpenWakeWordPhrase>,
    private val inference: OpenWakeWordInference,
) : WakeWordSession {
    /** Armed phrases with the classifier index of their model. */
    private var armed: List<Pair<Int, WakePhrase>> = emptyList()
    private var closed = false
    private var pending = ShortArray(0)
    private val mel = ArrayDeque<FloatArray>()
    private val embeddings = ArrayDeque<FloatArray>()
    private var nextStart: Long? = null

    init { reset() }

    override suspend fun setPhrases(phrases: List<WakePhrase>): List<PhraseOutcome> {
        val accepted = mutableListOf<Pair<Int, WakePhrase>>()
        val outcomes = phrases.map { candidate ->
            val index = models.indexOfFirst { it.modelId == candidate.modelId }
            val rejection = when {
                candidate.language != WakeLanguage.English -> PhraseRejection.UNSUPPORTED_LANGUAGE
                index < 0 -> PhraseRejection.UNPRONOUNCEABLE
                // A repeated model counts as beyond the bound: it would add no new classifier.
                accepted.size >= OpenWakeWordEngine.MAX_PHRASES || accepted.any { it.first == index } ->
                    PhraseRejection.TOO_MANY
                else -> null
            }
            if (rejection != null) PhraseOutcome.Rejected(candidate, rejection) else {
                accepted += index to candidate
                PhraseOutcome.Accepted(candidate)
            }
        }
        armed = accepted
        reset()
        return outcomes
    }

    override fun process(frame: AudioFrame): WakeWordHit? {
        if (armed.isEmpty() || !accepts(frame)) return null
        if (nextStart != null && frame.start.value != nextStart) reset()
        nextStart = frame.start.value + FRAME
        val merged = pending + frame.samples
        if (merged.size < MEL_PAD + FRAME) {
            pending = merged
            return null
        }
        val input = FloatArray(MEL_PAD + FRAME) { merged[it].toFloat() }
        pending = merged.copyOfRange(FRAME, merged.size)
        updateEmbedding(input)
        return score(frame)
    }

    private fun accepts(frame: AudioFrame): Boolean = !closed && frame.samples.size == FRAME

    private fun updateEmbedding(input: FloatArray) {
        val rows = inference.mel(input)
        require(rows.size % MEL_BINS == 0 && rows.isNotEmpty())
        for (offset in rows.indices step MEL_BINS) {
            mel.addLast(FloatArray(MEL_BINS) { rows[offset + it] / 10f + 2f })
            if (mel.size > MEL_ROWS) mel.removeFirst()
        }
        val flatMel = FloatArray(MEL_ROWS * MEL_BINS)
        mel.forEachIndexed { i, row -> row.copyInto(flatMel, i * MEL_BINS) }
        val embedding = inference.embedding(flatMel)
        require(embedding.size == EMB_SIZE)
        embeddings.addLast(embedding.copyOf())
        if (embeddings.size > EMB_ROWS) embeddings.removeFirst()
    }

    private fun score(frame: AudioFrame): WakeWordHit? {
        if (embeddings.size < EMB_ROWS) return null
        val flatEmbeddings = FloatArray(EMB_ROWS * EMB_SIZE)
        embeddings.forEachIndexed { i, row -> row.copyInto(flatEmbeddings, i * EMB_SIZE) }
        var best: WakeWordHit? = null
        var bestMargin = Float.NEGATIVE_INFINITY
        val end = SamplePosition(frame.start.value + MEL_PAD)
        for ((classifier, phrase) in armed) {
            val score = inference.score(classifier, flatEmbeddings)
            val margin = score - phrase.sensitivity.threshold
            if (margin > bestMargin) {
                bestMargin = margin
                best = WakeWordHit(phrase, DetectionConfidence(score), end)
            }
        }
        return best
    }

    override fun reset() {
        pending = ShortArray(0)
        mel.clear()
        repeat(MEL_ROWS) { mel.addLast(FloatArray(MEL_BINS) { 1f }) }
        embeddings.clear()
        nextStart = null
    }

    override fun close() {
        if (!closed) {
            closed = true
            inference.close()
            reset()
        }
    }
}
