package com.letta.mobile.data.voice.wake.openwakeword

import com.letta.mobile.data.voice.WakeLanguage
import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.WakeWordEngineId
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.wake.DetectionConfidence
import com.letta.mobile.data.voice.wake.PhraseOutcome
import com.letta.mobile.data.voice.wake.PhraseRejection
import com.letta.mobile.data.voice.wake.WakePhraseKind
import com.letta.mobile.data.voice.wake.WakeWordEngine
import com.letta.mobile.data.voice.wake.WakeWordEngineDescriptor
import com.letta.mobile.data.voice.wake.WakeWordHit
import com.letta.mobile.data.voice.wake.WakeWordOpenFailure
import com.letta.mobile.data.voice.wake.WakeWordSession
import com.letta.mobile.data.voice.wake.WakeWordSessionResult
import com.letta.mobile.data.voice.wake.assets.ReadyWakeWordAssets
import kotlinx.coroutines.CancellationException

/** Platform inference for one selected wake model. Input and output arrays use ONNX row-major order. */
interface OpenWakeWordInference {
    /** Produces flattened 32-bin mel rows from 1760 signed PCM samples. */
    fun mel(samples: FloatArray): FloatArray
    /** Produces one 96-value embedding from 76 flattened 32-bin mel rows. */
    fun embedding(mel: FloatArray): FloatArray
    /** Scores 16 flattened 96-value embeddings. */
    fun score(embeddings: FloatArray): Float
    /** Releases platform inference resources. */
    fun close()
}

/** Loads verified in-memory model bytes on a platform. */
fun interface OpenWakeWordInferenceFactory {
    /** Opens the three model sessions. */
    fun open(mel: ByteArray, embedding: ByteArray, wake: ByteArray): OpenWakeWordInference
}

/** Inference factory for platforms without an ONNX Runtime adapter. */
object UnavailableOpenWakeWordInferenceFactory : OpenWakeWordInferenceFactory {
    override fun open(mel: ByteArray, embedding: ByteArray, wake: ByteArray): OpenWakeWordInference =
        throw UnsupportedOperationException("openWakeWord unavailable")
}

/**
 * Fixed-model wake engine; instantiate a new engine when the selected model changes. Once warmed
 * up, each frame produces a raw score; the listener alone applies sensitivity and cooldown gates.
 */
class OpenWakeWordEngine(
    private val model: OpenWakeWordPhrase,
    private val inferenceFactory: OpenWakeWordInferenceFactory,
) : WakeWordEngine {

    override val descriptor: WakeWordEngineDescriptor = WakeWordEngineDescriptor(
        id = WakeWordEngineId("openwakeword"),
        phraseKinds = setOf(WakePhraseKind.FIXED_SET),
        languages = setOf(WakeLanguage.English),
        maxPhrases = 1,
        format = AudioFrameFormat(sampleRateHz = SAMPLE_RATE, frameSamples = FRAME),
        requiredAssets = listOf(OpenWakeWordSharedModels.mel, OpenWakeWordSharedModels.embedding, model.asset),
    )

    override suspend fun open(assets: ReadyWakeWordAssets): WakeWordSessionResult {
        if (!assets.covers(descriptor.requiredAssets)) return WakeWordSessionResult.Failed(WakeWordOpenFailure.ASSET_MISSING)
        return try {
            val mel = assets.handle(OpenWakeWordSharedModels.mel.id)!!.bytes()
            val embedding = assets.handle(OpenWakeWordSharedModels.embedding.id)!!.bytes()
            val wake = assets.handle(model.asset.id)!!.bytes()
            WakeWordSessionResult.Opened(Session(model, inferenceFactory.open(mel, embedding, wake)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: UnsupportedOperationException) {
            WakeWordSessionResult.Failed(WakeWordOpenFailure.UNSUPPORTED_PLATFORM)
        } catch (_: Exception) {
            WakeWordSessionResult.Failed(WakeWordOpenFailure.ENGINE_FAILED)
        }
    }
}

private const val SAMPLE_RATE = 16_000
private const val FRAME = 1_280
private const val MEL_PAD = 480
private const val MEL_ROWS = 76
private const val MEL_BINS = 32
private const val EMB_ROWS = 16
private const val EMB_SIZE = 96

private class Session(
    private val model: OpenWakeWordPhrase,
    private val inference: OpenWakeWordInference,
) : WakeWordSession {
    private var phrase: WakePhrase? = null
    private var closed = false
    private var pending = ShortArray(0)
    private val mel = ArrayDeque<FloatArray>()
    private val embeddings = ArrayDeque<FloatArray>()
    private var nextStart: Long? = null

    init { reset() }

    override suspend fun setPhrases(phrases: List<WakePhrase>): List<PhraseOutcome> {
        phrase = null
        val outcomes = phrases.map { candidate ->
            val rejection = when {
                candidate.language != WakeLanguage.English -> PhraseRejection.UNSUPPORTED_LANGUAGE
                candidate.modelId != model.modelId -> PhraseRejection.UNPRONOUNCEABLE
                phrase != null -> PhraseRejection.TOO_MANY
                else -> null
            }
            if (rejection != null) PhraseOutcome.Rejected(candidate, rejection) else {
                phrase = candidate
                PhraseOutcome.Accepted(candidate)
            }
        }
        reset()
        return outcomes
    }

    override fun process(frame: AudioFrame): WakeWordHit? {
        val selected = phrase ?: return null
        if (!accepts(frame)) return null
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
        return score(frame, selected)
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

    private fun score(frame: AudioFrame, selected: WakePhrase): WakeWordHit? {
        if (embeddings.size < EMB_ROWS) return null
        val flatEmbeddings = FloatArray(EMB_ROWS * EMB_SIZE)
        embeddings.forEachIndexed { i, row -> row.copyInto(flatEmbeddings, i * EMB_SIZE) }
        val score = inference.score(flatEmbeddings)
        val end = frame.start.value + MEL_PAD
        return WakeWordHit(selected, DetectionConfidence(score), SamplePosition(end))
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
