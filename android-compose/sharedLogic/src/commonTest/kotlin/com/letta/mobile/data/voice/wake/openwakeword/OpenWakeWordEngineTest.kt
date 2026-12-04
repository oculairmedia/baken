package com.letta.mobile.data.voice.wake.openwakeword

import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.WakeSensitivity
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.wake.WakeWordSessionResult
import com.letta.mobile.data.voice.wake.assets.ReadyWakeWordAssets
import com.letta.mobile.data.voice.wake.assets.WakeAssetHandle
import com.letta.mobile.data.voice.wake.assets.WakeWordAsset
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenWakeWordEngineTest {
    @Test
    fun catalogMatchesPrototype() {
        val expected = listOf(
            "hey_jarvis_v0.1", "hey_mycroft_v0.1", "alexa_v0.1", "hey_alba", "computer_v2",
            "hey_chatterbox", "mirror_mirror", "r2d2", "alexa_v1",
        )
        assertEquals(expected, OpenWakeWordCatalog.phrases.map { it.id })
        assertEquals(0.8f, OpenWakeWordCatalog.default.defaultThreshold)
        assertEquals("Hey Alba", OpenWakeWordCatalog.default.spokenLabel)
    }

    @Test
    fun windowsThresholdAndCooldown() = runTest {
        val fake = FakeInference()
        val engine = OpenWakeWordEngine(inferenceFactory = OpenWakeWordInferenceFactory { _, _, _ -> fake }, framesAbove = 2)
        val assets = ReadyWakeWordAssets(engine.descriptor.requiredAssets.associate { asset ->
            asset.id to object : WakeAssetHandle {
                override val asset: WakeWordAsset = asset
                override suspend fun bytes(): ByteArray = byteArrayOf(1)
            }
        })
        val session = (engine.open(assets) as WakeWordSessionResult.Opened).session
        session.setPhrases(listOf(WakePhrase("Hey Alba", sensitivity = WakeSensitivity(0.2f))))
        fun frame(i: Int) = AudioFrame(ShortArray(1280) { i.toShort() }, SamplePosition(i * 1280L))
        for (i in 0 until 17) assertNull(session.process(frame(i)))
        assertEquals(16, fake.melCalls)
        assertEquals(1, fake.scoreCalls)
        val hit = assertNotNull(session.process(frame(17)))
        assertEquals(17 * 1280L + 480, hit.position.value)
        assertEquals(1f, fake.firstMelContextValue)
        for (i in 18 until 42) assertNull(session.process(frame(i)))
        assertNotNull(session.process(frame(42)))
        session.reset()
        assertNull(session.process(frame(43)))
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
            return 0.9f
        }
        override fun close() { closed = true }
    }
}
