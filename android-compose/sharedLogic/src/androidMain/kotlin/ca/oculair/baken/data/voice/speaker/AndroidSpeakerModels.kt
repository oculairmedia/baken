package ca.oculair.baken.data.voice.speaker

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/** The speaker model on ONNX Runtime, CPU execution, the same runtime as the wake models. */
internal object AndroidSpeakerModels : SpeakerModelFactory {
    override fun open(bytes: ByteArray): SpeakerEmbeddingModel {
        val environment = OrtEnvironment.getEnvironment()
        val session = OrtSession.SessionOptions().use { options -> environment.createSession(bytes, options) }
        return OrtSpeakerModel(environment, session)
    }
}

private class OrtSpeakerModel(private val environment: OrtEnvironment, private val session: OrtSession) : SpeakerEmbeddingModel {
    private val input = session.inputNames.first()

    override fun embed(features: FloatArray, frames: Int): FloatArray {
        val shape = longArrayOf(1, frames.toLong(), SpeakerFeatures.BINS.toLong())
        return OnnxTensor.createTensor(environment, FloatBuffer.wrap(features), shape).use { tensor ->
            session.run(mapOf(input to tensor)).use { result ->
                val buffer = (result[0] as OnnxTensor).floatBuffer
                FloatArray(buffer.remaining()).also { buffer.get(it) }
            }
        }
    }

    override fun close() = session.close()
}
