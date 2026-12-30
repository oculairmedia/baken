package ca.oculair.baken.data.voice.speaker

import ca.oculair.baken.data.voice.wake.assets.Sha256Digest
import ca.oculair.baken.data.voice.wake.assets.WakeAssetId
import ca.oculair.baken.data.voice.wake.assets.WakeWordAsset
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/**
 * A voice's direction in the speaker model's embedding space, unit length. Compared only with
 * another embedding of the same model. Never logged: [toString] prints its size only.
 */
class SpeakerEmbedding internal constructor(internal val values: FloatArray) {
    /** Cosine similarity with [other], from -1 (opposite) to 1 (same direction). */
    fun similarity(other: SpeakerEmbedding): Float {
        require(other.values.size == values.size) { "Embeddings of different models" }
        var dot = 0.0
        for (i in values.indices) dot += values[i] * other.values[i]
        return dot.toFloat()
    }

    override fun toString(): String = "SpeakerEmbedding(dimensions=${values.size})"

    /** Normalisation. */
    companion object {
        /** [raw] scaled to unit length, or null when it is all zero or not finite. */
        fun normalized(raw: FloatArray): SpeakerEmbedding? {
            var sum = 0.0
            for (value in raw) sum += value.toDouble() * value
            val norm = sqrt(sum)
            if (!norm.isFinite() || norm == 0.0) return null
            return SpeakerEmbedding(FloatArray(raw.size) { (raw[it] / norm).toFloat() })
        }

        /** The normalised mean of [embeddings]; null when there are none or they cancel out. */
        fun mean(embeddings: List<SpeakerEmbedding>): SpeakerEmbedding? {
            val first = embeddings.firstOrNull() ?: return null
            val sum = FloatArray(first.values.size)
            embeddings.forEach { embedding -> embedding.values.forEachIndexed { i, value -> sum[i] += value } }
            return normalized(sum)
        }
    }
}

/**
 * One opened speaker-embedding model: log mel features in (frame-major, [SpeakerFeatures.BINS] per
 * frame), the raw embedding out. Implementations wrap a platform inference runtime and may block;
 * they must be safe to call from one coroutine at a time and release native memory on [close].
 */
interface SpeakerEmbeddingModel : AutoCloseable {
    /** The embedding of [features], [frames] frames long. */
    fun embed(features: FloatArray, frames: Int): FloatArray
}

/** Opens a speaker model from its verified bytes on this platform. */
fun interface SpeakerModelFactory {
    /** The model in [bytes]; throws when the runtime cannot open it. */
    fun open(bytes: ByteArray): SpeakerEmbeddingModel
}

/**
 * Whose voice a stretch of speech sounds like, as a [SpeakerEmbedding]. Text-independent: any
 * words, from about half a second of voice. Runs entirely on the device; nothing is sent anywhere.
 * This is an interruption preference, not authentication: a recording of the person passes.
 */
interface SpeakerVerifier {
    /** Which model the embeddings come from; a template from another model is not comparable. */
    val modelId: String

    /** The embedding of [samples] (16 kHz mono), or null when there is too little audio to judge. */
    suspend fun embed(samples: ShortArray): SpeakerEmbedding?
}

/**
 * A [SpeakerVerifier] over an opened [model]: Kaldi filterbank features, the model, unit length, on
 * [dispatcher] (the model blocks; one call at a time).
 */
internal class ModelSpeakerVerifier(
    private val model: SpeakerEmbeddingModel,
    override val modelId: String = SpeakerModels.MODEL_ID,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SpeakerVerifier, AutoCloseable {
    private val mutex = Mutex()

    override suspend fun embed(samples: ShortArray): SpeakerEmbedding? {
        val frames = SpeakerFeatures.frames(samples.size)
        if (frames < MIN_FRAMES) return null
        return mutex.withLock {
            withContext(dispatcher) {
                val features = SpeakerFeatures.compute(samples)
                val raw = try {
                    model.embed(features, frames)
                } finally {
                    features.fill(0f)
                }
                SpeakerEmbedding.normalized(raw).also { raw.fill(0f) }
            }
        }
    }

    override fun close() = model.close()

    /** Limits. */
    companion object {
        /** The fewest 10 ms frames judged: 300 ms of audio. */
        const val MIN_FRAMES: Int = 30
    }
}

/**
 * The pinned speaker model: 3D-Speaker's CAM++ trained on VoxCeleb (English, 16 kHz, 512-dimension
 * embeddings; Apache-2.0, iic/speech_campplus_sv_en_voxceleb_16k), in the ONNX export sherpa-onnx
 * publishes. Delivered like the wake front end: the host serves it from its wake model catalog
 * (`voice.v2.wake.asset`, model id [HOST_MODEL_ID]) and the client accepts only these exact bytes.
 */
internal object SpeakerModels {
    /** The id recorded in an enrollment template; a template of another id is discarded. */
    const val MODEL_ID: String = "campplus_en_voxceleb_16k_v1"

    /** The model's id in the host's wake catalog. */
    const val HOST_MODEL_ID: String = "speaker_campplus_en_16k"

    /** The model file's pin. */
    val campPlus: WakeWordAsset = WakeWordAsset(
        WakeAssetId("$HOST_MODEL_ID.onnx"),
        29_596_979,
        Sha256Digest("98daf9bcf1c8abf3db374fec4c27a5eda7c58705bb3f180d057b085a72a88bb5"),
    )
}
