package com.letta.mobile.data.voice.wake.openwakeword

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/** ONNX Runtime inference using CPU execution on Android. */
object AndroidOpenWakeWordInferenceFactory : OpenWakeWordInferenceFactory {
    override fun open(mel: ByteArray, embedding: ByteArray, wake: ByteArray): OpenWakeWordInference {
        val environment = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions()
        var melSession: OrtSession? = null
        var embeddingSession: OrtSession? = null
        var succeeded = false
        try {
            melSession = environment.createSession(mel, options)
            embeddingSession = environment.createSession(embedding, options)
            val wakeSession = environment.createSession(wake, options)
            val inference = AndroidInference(environment, melSession, embeddingSession, wakeSession)
            succeeded = true
            return inference
        } finally {
            if (!succeeded) {
                melSession?.close()
                embeddingSession?.close()
            }
            options.close()
        }
    }
}

private class AndroidInference(
    private val environment: OrtEnvironment,
    private val melSession: OrtSession,
    private val embeddingSession: OrtSession,
    private val wakeSession: OrtSession,
) : OpenWakeWordInference {
    override fun mel(samples: FloatArray): FloatArray = run(melSession, samples, longArrayOf(1, samples.size.toLong()))

    override fun embedding(mel: FloatArray): FloatArray = run(embeddingSession, mel, longArrayOf(1, 76, 32, 1))

    override fun score(embeddings: FloatArray): Float = run(wakeSession, embeddings, longArrayOf(1, 16, 96))[0]

    private fun run(session: OrtSession, input: FloatArray, shape: LongArray): FloatArray =
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), shape).use { tensor ->
            session.run(mapOf(session.inputNames.first() to tensor)).use { result ->
                val buffer = (result[0] as OnnxTensor).floatBuffer
                FloatArray(buffer.remaining()).also { buffer.get(it) }
            }
        }

    override fun close() {
        melSession.close()
        embeddingSession.close()
        wakeSession.close()
    }
}
