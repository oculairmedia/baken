package com.letta.mobile.data.voice.speaker

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.letta.mobile.data.voice.audio.pcm.WavCodec
import com.letta.mobile.data.voice.audio.pcm.WavParse
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.sqrt

/** The pinned speaker model on the JVM's ONNX Runtime, as Android runs it. */
internal object JvmSpeakerModels : SpeakerModelFactory {
    override fun open(bytes: ByteArray): SpeakerEmbeddingModel {
        val environment = OrtEnvironment.getEnvironment()
        val session = OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            environment.createSession(bytes, options)
        }
        return object : SpeakerEmbeddingModel {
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
    }
}

/**
 * The real audio and model the speaker tests run: the pinned model Gradle resolved (`letta.speakerModel`),
 * accepted only when it matches the app's pin, and the LibriSpeech fixture clips under `voice/speaker/`.
 *
 * Fixture provenance: 16 kHz mono 16-bit WAV clips cut from LibriSpeech `test-clean` (Panayotov et al.,
 * CC BY 4.0, https://www.openslr.org/12), loudness-normalised to -24 dBFS RMS, used only by these tests.
 * - `enroll_a_1..4`: speaker 1089, 3 s each, the person's enrollment.
 * - `a_1..6`: speaker 1089, other utterances, 1.2 s, the person barging in.
 * - `b_1..6`: speaker 4077, another voice.
 * - `c_1..6`: speaker 8230, the test-clean voice closest to 1089, the hardest other voice.
 * - `tv_1..4`: two other speakers mixed (121+237, 61+1580, 260+5105, 2300+4992) over pink noise, TV-like speech.
 * - `noise_1..2`: amplitude-modulated pink noise (synthetic), non-speech noise.
 * - `reply_1..2`: speakers 6829 and 5639, 3 s, the app's own reply mixed in as residual echo.
 */
internal object RealSpeakerAudio {
    val verifier: ModelSpeakerVerifier by lazy {
        val path = checkNotNull(System.getProperty("letta.speakerModel")) { "letta.speakerModel is not set (run through Gradle)" }
        val bytes = File(path).readBytes()
        check(SpeakerModels.campPlus.let { pin -> bytes.size.toLong() == pin.byteSize && sha256(bytes) == pin.sha256.hex }) {
            "The resolved speaker model does not match its pin"
        }
        ModelSpeakerVerifier(JvmSpeakerModels.open(bytes))
    }

    /** The 16 kHz mono samples of fixture [name] (without `.wav`). */
    fun clip(name: String): ShortArray {
        val bytes = checkNotNull(javaClass.getResource("/voice/speaker/$name.wav")) { "missing fixture $name" }.readBytes()
        val audio = (WavCodec.parse(bytes) as WavParse.Decoded).audio
        check(audio.format.sampleRateHz == SpeakerFeatures.SAMPLE_RATE_HZ && audio.format.channels == 1)
        return audio.samples
    }

    /** [speech] with [echo] under it at [db] relative loudness (the reply leaking past echo cancellation). */
    fun withEcho(speech: ShortArray, echo: ShortArray, db: Double): ShortArray {
        val gain = rms(speech) / rms(echo) * Math.pow(10.0, db / 20)
        return ShortArray(speech.size) { i ->
            (speech[i] + echo[i % echo.size] * gain).coerceIn(Short.MIN_VALUE.toDouble(), Short.MAX_VALUE.toDouble()).toInt().toShort()
        }
    }

    private fun rms(samples: ShortArray): Double = sqrt(samples.sumOf { it.toDouble() * it } / samples.size)

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    val enrolled = (1..6).map { "a_$it" }
    val otherVoice = (1..6).map { "b_$it" }
    val closestOther = (1..6).map { "c_$it" }
    val tv = (1..4).map { "tv_$it" }
    val noise = (1..2).map { "noise_$it" }
}
