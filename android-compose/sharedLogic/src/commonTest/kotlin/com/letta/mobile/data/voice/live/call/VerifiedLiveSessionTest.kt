package com.letta.mobile.data.voice.live.call

import com.letta.mobile.data.voice.live.FakeCapture
import com.letta.mobile.data.voice.live.FakeLiveVoiceSession
import com.letta.mobile.data.voice.live.FakeOpusCodec
import com.letta.mobile.data.voice.live.FakeTrackingPlayer
import com.letta.mobile.data.voice.live.port.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceConfig
import com.letta.mobile.data.voice.live.LiveVoiceDriver
import com.letta.mobile.data.voice.live.port.LiveVoiceItemId
import com.letta.mobile.data.voice.live.LiveVoicePhase
import com.letta.mobile.data.voice.live.pcmBytes
import com.letta.mobile.data.voice.speaker.BargeInGate
import com.letta.mobile.data.voice.speaker.LiveSpeakerCheck
import com.letta.mobile.data.voice.speaker.SpeakerEmbedding
import com.letta.mobile.data.voice.speaker.SpeakerGate
import com.letta.mobile.data.voice.speaker.SpeakerTemplate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val ITEM = LiveVoiceItemId("item-1")

/** The enrolled person's microphone samples carry this value; anyone else's another. */
private const val ENROLLED: Short = 7
private const val SOMEONE_ELSE: Short = 3

/** A gate that recognises the person by the value of the samples it is shown. */
private class ValueGate : BargeInGate {
    val judged = mutableListOf<Int>()

    override suspend fun admits(samples: ShortArray): Boolean {
        judged += samples.size
        return samples.count { it == ENROLLED } > samples.size / 2
    }
}

/** A call as [HostLiveVoiceCalls] builds it for an enrolled voice: 100 ms judged, 40 ms after speech-started, at 24 kHz. */
@OptIn(ExperimentalCoroutinesApi::class)
private class VetoRig(private val test: TestScope, enrolled: Boolean = true, unavailable: BargeInGate? = null) {
    val host = FakeLiveVoiceSession()
    val capture = FakeCapture()
    val speaker = FakeTrackingPlayer()
    val gate = ValueGate()
    val declined = mutableListOf<LiveVoiceItemId?>()
    val decisions = mutableListOf<Pair<LiveVoiceItemId?, String>>()
    private val check = LiveSpeakerCheck(unavailable ?: gate, 24_000, windowSamples = 2_400, waitSamples = 960)
    private val player = PlayingTracker(speaker)
    val driver = if (enrolled) {
        LiveVoiceDriver(
            VerifiedLiveSession(host, check, { player.playing }, { item, code -> decisions += item to code }) { declined += it },
            CheckedCapture(capture, check), player, FakeOpusCodec(), LiveVoiceConfig(reportEverySamples = 1),
            MutableStateFlow(false), StandardTestDispatcher(test.testScheduler),
        )
    } else {
        LiveVoiceDriver(
            host, capture, speaker, FakeOpusCodec(), LiveVoiceConfig(reportEverySamples = 1),
            MutableStateFlow(false), StandardTestDispatcher(test.testScheduler),
        )
    }
    val call = test.async { driver.run() }

    fun settle() = test.runCurrent()

    /** The microphone hears [blocks] 80 ms blocks of [value]. */
    fun speak(value: Short, blocks: Int) {
        repeat(blocks) { capture.feed(pcmBytes(1_920, value)) }
        settle()
    }

    /** The host's reply is playing: 1 920 samples submitted, 400 rendered. */
    suspend fun playing() {
        host.speak(ITEM, deltas = 4, samples = 480)
        host.pump(4)
        settle()
        speaker.awaitSubmitted(1_920)
        speaker.render(400)
        settle()
    }

    suspend fun finish() {
        driver.end()
        settle()
        call.await()
    }
}

/**
 * The live call with an enrolled voice: the host's speech-started over a playing reply waits for the
 * speaker check. Someone else keeps the reply playing and the host is told to continue; the person interrupts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VerifiedLiveSessionTest {
    @Test
    fun someoneElseSpeakingOverTheReplyDoesNotStopItAndTheHostIsToldToContinue() = runTest {
        val rig = VetoRig(this)
        rig.settle()
        rig.playing()
        rig.speak(SOMEONE_ELSE, 1)
        rig.host.hearSpeech()
        rig.settle()
        assertTrue(rig.speaker.playing, "nothing stops while the speaker is checked")
        rig.speak(SOMEONE_ELSE, 1)

        assertTrue(rig.speaker.playing, "the reply goes on")
        assertTrue(rig.host.sent.none { it === LiveVoiceCommand.CancelResponse })
        assertTrue(rig.host.truncations.isEmpty())
        assertEquals(listOf<LiveVoiceItemId?>(ITEM), rig.declined, "the host is told to let the reply continue")
        assertEquals(listOf<Pair<LiveVoiceItemId?, String>>(ITEM to "OTHER"), rig.decisions)
        assertEquals(LiveVoicePhase.SPEAKING, rig.driver.state.value.phase)
        rig.finish()
    }

    @Test
    fun theEnrolledPersonSpeakingOverTheReplyInterruptsIt() = runTest {
        val rig = VetoRig(this)
        rig.settle()
        rig.playing()
        rig.speak(ENROLLED, 1)
        rig.host.hearSpeech()
        rig.settle()
        rig.speak(ENROLLED, 1)

        assertFalse(rig.speaker.playing, "playback is cleared")
        assertTrue(rig.host.sent.any { it === LiveVoiceCommand.CancelResponse })
        assertEquals(listOf(ITEM to 400L), rig.host.truncations, "truncated at what was actually played")
        assertTrue(rig.declined.isEmpty())
        assertEquals(listOf<Pair<LiveVoiceItemId?, String>>(ITEM to "ENROLLED"), rig.decisions)
        assertEquals(1_600, rig.gate.judged.single(), "judged on the 100 ms window, resampled to the model's 16 kHz")
        rig.finish()
    }

    @Test
    fun unavailableVerifierIsDistinguishedFromEnrolledSpeechWithoutBlockingInterruption() = runTest {
        val template = SpeakerTemplate("fixture", checkNotNull(SpeakerEmbedding.normalized(floatArrayOf(1f, 0f))))
        val rig = VetoRig(this, unavailable = SpeakerGate({ null }, template, SpeakerGate.DEFAULT_THRESHOLD))
        rig.settle()
        rig.playing()
        rig.speak(ENROLLED, 1)
        rig.host.hearSpeech()
        rig.settle()
        assertTrue(rig.speaker.playing)
        rig.speak(ENROLLED, 1)

        assertEquals(listOf<Pair<LiveVoiceItemId?, String>>(ITEM to "UNAVAILABLE"), rig.decisions)
        assertTrue(rig.host.sent.any { it === LiveVoiceCommand.CancelResponse })
        assertEquals(listOf(ITEM to 400L), rig.host.truncations)
        rig.finish()
    }

    @Test
    fun speechStoppingBeforeTheWaitIsJudgedOnWhatWasHeard() = runTest {
        val rig = VetoRig(this)
        rig.settle()
        rig.playing()
        rig.speak(ENROLLED, 1)
        rig.host.hearSpeech()
        rig.settle()
        rig.host.hearSilence()
        rig.settle()
        assertEquals(1, rig.gate.judged.size)
        assertFalse(rig.speaker.playing)
        assertTrue(rig.host.sent.any { it === LiveVoiceCommand.CancelResponse })
        assertTrue(rig.driver.state.value.phase != LiveVoicePhase.HEARING, "the stop the host sent meanwhile still arrives")
        rig.finish()
    }

    @Test
    fun speechWhileNothingPlaysIsNeverChecked() = runTest {
        val rig = VetoRig(this)
        rig.settle()
        rig.host.hearSpeech()
        rig.settle()
        assertEquals(LiveVoicePhase.HEARING, rig.driver.state.value.phase)
        assertTrue(rig.gate.judged.isEmpty())
        rig.finish()
    }

    @Test
    fun withoutEnrollmentTheHostsSpeechStartedInterruptsAtOnceAsBefore() = runTest {
        val rig = VetoRig(this, enrolled = false)
        rig.settle()
        rig.playing()
        rig.host.hearSpeech()
        rig.settle()
        assertFalse(rig.speaker.playing)
        assertTrue(rig.host.sent.any { it === LiveVoiceCommand.CancelResponse })
        rig.finish()
    }

    @Test
    fun aPressStillInterruptsWhileTheSpeakerIsChecked() = runTest {
        val rig = VetoRig(this)
        rig.settle()
        rig.playing()
        rig.host.hearSpeech()
        rig.settle()
        rig.driver.interrupt()
        rig.settle()
        assertFalse(rig.speaker.playing)
        assertTrue(rig.host.sent.any { it === LiveVoiceCommand.CancelResponse })
        rig.finish()
    }
}
