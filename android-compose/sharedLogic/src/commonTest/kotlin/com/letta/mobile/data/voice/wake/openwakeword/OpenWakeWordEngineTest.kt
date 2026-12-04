package com.letta.mobile.data.voice.wake.openwakeword

import com.letta.mobile.data.voice.WakeModelId
import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.WakeSensitivity
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.wake.WakeWordOpenFailure
import com.letta.mobile.data.voice.wake.WakeWordSessionResult
import com.letta.mobile.data.voice.wake.PhraseOutcome
import com.letta.mobile.data.voice.wake.PhraseRejection
import com.letta.mobile.data.voice.wake.WakeWordSession
import com.letta.mobile.data.voice.wake.assets.ReadyWakeWordAssets
import com.letta.mobile.data.voice.wake.assets.WakeAssetHandle
import com.letta.mobile.data.voice.wake.assets.WakeWordAsset
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenWakeWordEngineTest {
    private fun model(id: String) = OpenWakeWordPhrase(WakeModelId(id), "Label $id", "$id.onnx", "a".repeat(64), 1, 0.2f, "test", false)

    private fun assetsFor(engine: OpenWakeWordEngine) =
        ReadyWakeWordAssets(engine.descriptor.requiredAssets.associate { asset ->
            asset.id to object : WakeAssetHandle {
                override val asset: WakeWordAsset = asset
                override suspend fun bytes(): ByteArray = byteArrayOf(1)
            }
        })

    private fun frame(i: Int) = AudioFrame(ShortArray(1280) { i.toShort() }, SamplePosition(i * 1280L))

    private suspend fun open(models: List<OpenWakeWordPhrase>, fake: FakeInference): WakeWordSession {
        val engine = OpenWakeWordEngine(models, OpenWakeWordInferenceFactory { _, _, classifiers ->
            fake.classifierCount = classifiers.size
            fake
        })
        return (engine.open(assetsFor(engine)) as WakeWordSessionResult.Opened).session
    }

    @Test
    fun onlyTheSecondArmedPhraseFiresAndReportsItsModelId() = runTest {
        val fake = FakeInference(scores = mapOf(0 to 0.1f, 1 to 0.9f))
        val models = listOf(model("one"), model("two"))
        val session = open(models, fake)
        val phrases = models.map { it.wakePhrase().copy(sensitivity = WakeSensitivity(0.5f)) }
        assertTrue(session.setPhrases(phrases).all { it is PhraseOutcome.Accepted })
        for (i in 0 until 16) assertNull(session.process(frame(i)))
        val hit = assertNotNull(session.process(frame(16)))
        assertEquals(WakeModelId("two"), hit.phrase.modelId)
        assertEquals(0.9f, hit.confidence.value)
        assertEquals(2, fake.classifierCount)
        assertEquals(listOf(0, 1), fake.scoredClassifiers.take(2))
    }

    @Test
    fun frontEndRunsOncePerFrameRegardlessOfPhraseCount() = runTest {
        val ids = (1..4).map { "m$it" }
        val fake = FakeInference()
        val models = ids.map(::model)
        val session = open(models, fake)
        session.setPhrases(models.take(1).map { it.wakePhrase() })
        for (i in 0 until 18) session.process(frame(i))
        val melOne = fake.melCalls
        val embeddingOne = fake.embeddingCalls
        assertEquals(2, fake.scoreCalls)
        session.setPhrases(models.map { it.wakePhrase() })
        fake.melCalls = 0
        fake.embeddingCalls = 0
        fake.scoreCalls = 0
        for (i in 0 until 18) session.process(frame(i))
        assertEquals(melOne, fake.melCalls)
        assertEquals(embeddingOne, fake.embeddingCalls)
        assertEquals(17, fake.melCalls)
        assertEquals(2 * 4, fake.scoreCalls)
    }

    @Test
    fun phrasesBeyondTheBoundAreRejectedAsTooMany() = runTest {
        val models = (1..OpenWakeWordEngine.MAX_PHRASES + 2).map { model("m$it") }
        val session = open(models, FakeInference())
        val outcomes = session.setPhrases(models.map { it.wakePhrase() })
        val bound = OpenWakeWordEngine.MAX_PHRASES
        assertTrue(outcomes.take(bound).all { it is PhraseOutcome.Accepted })
        outcomes.drop(bound).forEach {
            assertEquals(PhraseRejection.TOO_MANY, assertIs<PhraseOutcome.Rejected>(it).reason)
        }
        val engine = OpenWakeWordEngine(models, UnavailableOpenWakeWordInferenceFactory)
        assertEquals(bound, engine.descriptor.maxPhrases)
    }

    @Test
    fun scoresAreRawAndIdentitySurvivesLabelChange() = runTest {
        val fake = FakeInference()
        val session = open(listOf(model("model_a").copy(label = "Renamed label")), fake)
        val saved = WakePhrase("Old label", sensitivity = WakeSensitivity(0.01f), modelId = WakeModelId("model_a"))
        assertIs<PhraseOutcome.Accepted>(session.setPhrases(listOf(saved)).single())
        for (i in 0 until 16) assertNull(session.process(frame(i)))
        val first = assertNotNull(session.process(frame(16)))
        assertEquals(16 * 1280L + 480, first.position.value)
        assertEquals(0.1f, first.confidence.value)
        assertNotNull(session.process(frame(17)))
        assertEquals(1f, fake.firstMelContextValue)
        assertEquals(2, fake.scoreCalls)
        assertIs<PhraseOutcome.Rejected>(session.setPhrases(listOf(saved.copy(modelId = WakeModelId("other")))).single())
        session.close()
        assertTrue(fake.closed)
    }

    @Test
    fun melInputIsTheRawSlidingSampleWindowAndEmbeddingSeesTheScaledLast76Rows() = runTest {
        val fake = FakeInference(verifyPipeline = true)
        val models = listOf(model("one"))
        val session = open(models, fake)
        session.setPhrases(models.map { it.wakePhrase() })
        for (i in 0 until 20) session.process(ramp(i))
        assertEquals(19, fake.melCalls)
        assertEquals(19, fake.embeddingCalls)
        assertTrue(fake.verifiedRings >= 19)
    }

    @Test
    fun sizeOrDigestFailureWhileOpeningIsAssetCorrupt() = runTest {
        val models = listOf(model("one"))
        val engine = OpenWakeWordEngine(models, OpenWakeWordInferenceFactory { _, _, _ -> FakeInference() })
        val corrupt = ReadyWakeWordAssets(engine.descriptor.requiredAssets.associate { asset ->
            asset.id to object : WakeAssetHandle {
                override val asset: WakeWordAsset = asset
                override suspend fun bytes(): ByteArray = throw IllegalStateException("Wake asset no longer matches its pinned digest")
            }
        })
        assertEquals(
            WakeWordSessionResult.Failed(WakeWordOpenFailure.ASSET_CORRUPT),
            engine.open(corrupt),
        )
        val failing = OpenWakeWordEngine(models, OpenWakeWordInferenceFactory { _, _, _ -> error("ort") })
        assertEquals(WakeWordSessionResult.Failed(WakeWordOpenFailure.ENGINE_FAILED), failing.open(assetsFor(failing)))
    }

    /** Frame whose samples are their absolute stream index, so the mel window can be checked exactly. */
    private fun ramp(i: Int) = AudioFrame(ShortArray(1280) { (i * 1280 + it).toShort() }, SamplePosition(i * 1280L))

    private class FakeInference(
        private val scores: Map<Int, Float> = emptyMap(),
        private val verifyPipeline: Boolean = false,
    ) : OpenWakeWordInference {
        var verifiedRings = 0
        private val producedRows = ArrayDeque<FloatArray>()
        var classifierCount = 0
        var embeddingCalls = 0
        val scoredClassifiers = mutableListOf<Int>()
        var melCalls = 0
        var scoreCalls = 0
        var firstMelContextValue = 0f
        var closed = false
        override fun mel(samples: FloatArray): FloatArray {
            assertEquals(1760, samples.size)
            melCalls++
            if (verifyPipeline) {
                // Call n sees absolute samples (n - 1) * 1280 until (n - 1) * 1280 + 1760, unscaled.
                for (j in samples.indices) assertEquals(((melCalls - 1) * 1280 + j).toShort().toFloat(), samples[j])
                val rows = FloatArray(8 * 32) { (melCalls * 1000 + it / 32 * 10 + it % 32).toFloat() }
                for (r in 0 until 8) producedRows.addLast(FloatArray(32) { rows[r * 32 + it] / 10f + 2f })
                return rows
            }
            return FloatArray(8 * 32) { 10f }
        }
        override fun embedding(mel: FloatArray): FloatArray {
            assertEquals(76 * 32, mel.size)
            embeddingCalls++
            if (verifyPipeline) {
                val window = (List(76) { FloatArray(32) { 1f } } + producedRows).takeLast(76)
                assertContentEquals(window.flatMap { it.toList() }.toFloatArray(), mel)
                verifiedRings++
            }
            if (melCalls == 1) firstMelContextValue = mel.first()
            return FloatArray(96) { melCalls.toFloat() }
        }
        override fun score(classifier: Int, embeddings: FloatArray): Float {
            assertEquals(16 * 96, embeddings.size)
            assertTrue(classifier in 0 until classifierCount)
            scoreCalls++
            scoredClassifiers += classifier
            return scores[classifier] ?: 0.1f
        }
        override fun close() { closed = true }
    }
}
