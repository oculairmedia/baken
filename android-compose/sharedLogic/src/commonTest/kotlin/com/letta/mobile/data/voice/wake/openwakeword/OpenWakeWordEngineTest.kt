package com.letta.mobile.data.voice.wake.openwakeword

import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.WakeSensitivity
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.wake.WakeWordSessionResult
import com.letta.mobile.data.voice.wake.PhraseOutcome
import com.letta.mobile.data.voice.wake.assets.ReadyWakeWordAssets
import com.letta.mobile.data.voice.wake.assets.WakeAssetHandle
import com.letta.mobile.data.voice.wake.assets.WakeWordAsset
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenWakeWordEngineTest {
    @Test
    fun scoresAreRawAndIdentitySurvivesLabelChange() = runTest {
        val model = OpenWakeWordPhrase(
            "model_a", "Renamed label", "model_a.onnx", "a".repeat(64), 1, 0.2f, "test", false,
        )
        val fake = FakeInference()
        val engine = OpenWakeWordEngine(model, OpenWakeWordInferenceFactory { _, _, _ -> fake })
        val assets = ReadyWakeWordAssets(engine.descriptor.requiredAssets.associate { asset ->
            asset.id to object : WakeAssetHandle {
                override val asset: WakeWordAsset = asset
                override suspend fun bytes(): ByteArray = byteArrayOf(1)
            }
        })
        val session = (engine.open(assets) as WakeWordSessionResult.Opened).session
        val saved = WakePhrase("Old label", sensitivity = WakeSensitivity(0.01f), modelId = "model_a")
        assertIs<PhraseOutcome.Accepted>(session.setPhrases(listOf(saved)).single())
        fun frame(i: Int) = AudioFrame(ShortArray(1280) { i.toShort() }, SamplePosition(i * 1280L))
        for (i in 0 until 16) assertNull(session.process(frame(i)))
        val first = assertNotNull(session.process(frame(16)))
        assertEquals(16 * 1280L + 480, first.position.value)
        assertEquals(0.1f, first.confidence.value)
        assertNotNull(session.process(frame(17)))
        assertEquals(1f, fake.firstMelContextValue)
        assertEquals(2, fake.scoreCalls)
        assertIs<PhraseOutcome.Rejected>(session.setPhrases(listOf(saved.copy(modelId = "other"))).single())
        session.close()
        assertTrue(fake.closed)
    }

    private class FakeInference : OpenWakeWordInference {
        var melCalls = 0
        var scoreCalls = 0
        var firstMelContextValue = 0f
        var closed = false
        override fun mel(samples: FloatArray): FloatArray {
            assertEquals(1760, samples.size)
            melCalls++
            return FloatArray(8 * 32) { 10f }
        }
        override fun embedding(mel: FloatArray): FloatArray {
            assertEquals(76 * 32, mel.size)
            if (melCalls == 1) firstMelContextValue = mel.first()
            return FloatArray(96) { melCalls.toFloat() }
        }
        override fun score(embeddings: FloatArray): Float {
            assertEquals(16 * 96, embeddings.size)
            scoreCalls++
            return 0.1f
        }
        override fun close() { closed = true }
    }
}
