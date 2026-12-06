package com.letta.mobile.data.voice.speaker

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The filterbank matches Kaldi's (kaldi-native-fbank, dither 0, 80 bins, mean-normalised) on real speech. */
class SpeakerFeaturesParityTest {
    @Test
    fun matchesKaldiOnAFixtureClip() {
        val clip = RealSpeakerAudio.clip("a_1")
        val features = SpeakerFeatures.compute(clip)
        val frames = SpeakerFeatures.frames(clip.size)
        assertEquals(118, frames)
        // Reference values from kaldi_native_fbank.OnlineFbank on the same clip, minus each bin's mean.
        val expected = mapOf(
            (0 to 0) to 0.8768535f, (0 to 40) to 1.9730930f, (10 to 5) to 1.8837070f,
            (50 to 79) to 5.8987107f, (100 to 20) to -1.3068111f,
        )
        expected.forEach { (at, value) ->
            val actual = features[at.first * SpeakerFeatures.BINS + at.second]
            assertTrue(abs(actual - value) < 2e-3f, "frame ${at.first} bin ${at.second}: $actual vs $value")
        }
    }
}
