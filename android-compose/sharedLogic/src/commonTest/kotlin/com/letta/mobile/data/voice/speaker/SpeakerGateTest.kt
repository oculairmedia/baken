package com.letta.mobile.data.voice.speaker

import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.data.voice.speaker.clientstore.SpeakerTemplateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A verifier whose embedding is read off the audio's first sample: a direction in two dimensions. */
private class AngleVerifier(override val modelId: String = SpeakerModels.MODEL_ID) : SpeakerVerifier {
    var calls = 0
    var failure: Exception? = null

    override suspend fun embed(samples: ShortArray): SpeakerEmbedding? {
        calls++
        failure?.let { throw it }
        if (samples.size < 8_000) return null
        return direction(samples[0].toInt())
    }
}

/** A unit vector [degrees] round the circle. */
private fun direction(degrees: Int): SpeakerEmbedding? {
    val radians = degrees * kotlin.math.PI / 180
    return SpeakerEmbedding.normalized(floatArrayOf(kotlin.math.cos(radians).toFloat(), kotlin.math.sin(radians).toFloat()))
}

private fun voice(degrees: Int, samples: Int = 16_000) = ShortArray(samples) { if (it == 0) degrees.toShort() else 2_000 }

private fun template(degrees: Int) = SpeakerTemplate(SpeakerModels.MODEL_ID, checkNotNull(direction(degrees)))

class SpeakerGateTest {
    @Test
    fun admitsTheEnrolledVoiceAndRefusesOthers() = runTest {
        val verifier = AngleVerifier()
        val verdicts = mutableListOf<SpeakerVerdict>()
        val gate = SpeakerGate({ verifier }, template(0), threshold = 0.5f) { verdicts += it }
        assertTrue(gate.admits(voice(10)))
        assertFalse(gate.admits(voice(80)))
        assertFalse(gate.admits(voice(0, samples = 4_000)), "too little audio to tell is refused")
        assertEquals(listOf(SpeakerVerdict.ENROLLED, SpeakerVerdict.OTHER, SpeakerVerdict.OTHER), verdicts)
    }

    @Test
    fun aModelThatIsNotOpenOrFailsOrDiffersFallsBackToPlainBargeIn() = runTest {
        assertTrue(SpeakerGate({ null }, template(0), 0.5f).admits(voice(90)))
        val failing = AngleVerifier().apply { failure = IllegalStateException("ort") }
        assertTrue(SpeakerGate({ failing }, template(0), 0.5f).admits(voice(90)))
        assertTrue(SpeakerGate({ AngleVerifier(modelId = "other") }, template(0), 0.5f).admits(voice(90)))
    }

    @Test
    fun cancellationIsNotSwallowed() = runTest {
        val cancelled = AngleVerifier().apply { failure = CancellationException("stop") }
        val thrown = runCatching { SpeakerGate({ cancelled }, template(0), 0.5f).admits(voice(0)) }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
    }

    @Test
    fun enrollmentChecksQualityAndConsistencyThenKeepsOnlyTheMean() = runTest {
        val enrollment = SpeakerEnrollment(AngleVerifier())
        assertEquals(EnrollmentStep.Rejected(EnrollmentProblem.TOO_QUIET), enrollment.add(ShortArray(48_000) { if (it == 0) 0 else 50 }))
        assertEquals(EnrollmentStep.Rejected(EnrollmentProblem.TOO_LOUD), enrollment.add(ShortArray(48_000) { 32_767 }))
        assertEquals(EnrollmentStep.Rejected(EnrollmentProblem.TOO_SHORT), enrollment.add(voice(0, samples = 8_000)))
        assertEquals(EnrollmentStep.Accepted(1, complete = false), enrollment.add(voice(0, 48_000)))
        assertEquals(EnrollmentStep.Accepted(2, complete = false), enrollment.add(voice(20, 48_000)))
        assertEquals(EnrollmentStep.Rejected(EnrollmentProblem.INCONSISTENT), enrollment.add(voice(120, 48_000)))
        assertNull(enrollment.finish(), "two utterances are not enough")
        assertEquals(0, enrollment.accepted, "finishing forgets the embeddings")
    }

    @Test
    fun enrollmentWipesEveryUtteranceItIsGiven() = runTest {
        val enrollment = SpeakerEnrollment(AngleVerifier())
        val utterances = listOf(voice(0, 48_000), voice(5, 48_000), voice(10, 48_000))
        utterances.forEach { enrollment.add(it) }
        assertTrue(utterances.all { utterance -> utterance.all { it == 0.toShort() } })
        val template = assertNotNull(enrollment.finish())
        assertTrue(template.embedding.similarity(template(5).embedding) > 0.99f, "the reference is the normalised mean")
    }

    @Test
    fun theTemplateIsStoredOnlyAsItsVersionedEmbeddingAndAnotherModelsIsDropped() {
        val settings = InMemorySecureSettingsStore()
        val values = FloatArray(512) { if (it % 2 == 0) 1f else -1f }
        val enrolled = SpeakerTemplate(SpeakerModels.MODEL_ID, checkNotNull(SpeakerEmbedding.normalized(values)))
        SpeakerTemplateStore(settings).save(enrolled)
        val stored = checkNotNull(settings.getString(SpeakerTemplateStore.KEY))
        assertTrue(stored.startsWith("v1;${SpeakerModels.MODEL_ID};"))
        val reread = assertNotNull(SpeakerTemplateStore(settings).template.value)
        assertTrue(reread.embedding.similarity(enrolled.embedding) > 0.9999f)

        settings.putString(SpeakerTemplateStore.KEY, "v1;some_older_model;AAAA")
        assertNull(SpeakerTemplateStore(settings).template.value)
        assertNull(settings.getString(SpeakerTemplateStore.KEY), "an incompatible template is removed")
    }

    @Test
    fun withoutEnrollmentThereIsNoGate() {
        val voice = SpeakerVoice(SpeakerTemplateStore(InMemorySecureSettingsStore()), object : SpeakerVerifierSource {
            override fun ready(): SpeakerVerifier? = null
            override suspend fun open(): SpeakerVerifier? = null
        })
        assertNull(voice.gate(0.3f))
    }
}
