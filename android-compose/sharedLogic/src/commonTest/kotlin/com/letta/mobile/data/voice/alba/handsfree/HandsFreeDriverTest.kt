package com.letta.mobile.data.voice.alba.handsfree

import com.letta.mobile.data.voice.AudioLevel
import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.alba.FakeSidecar
import com.letta.mobile.data.voice.alba.AlbaFallbackReason
import com.letta.mobile.data.voice.alba.client.AlbaException
import com.letta.mobile.data.voice.alba.client.AlbaFailure
import com.letta.mobile.data.voice.alba.client.AlbaSpeechPart
import com.letta.mobile.data.voice.alba.live.AlbaCallConnector
import com.letta.mobile.data.voice.alba.live.AlbaCallSocket
import com.letta.mobile.data.voice.alba.live.AlbaDownlinkDecoder
import com.letta.mobile.data.voice.alba.live.AlbaUplinkEncoder
import com.letta.mobile.data.voice.alba.live.SocketEvent
import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.JobResponse
import com.letta.mobile.data.voice.alba.wire.TriageLease
import com.letta.mobile.data.voice.alba.wire.TriageResponse
import com.letta.mobile.data.voice.alba.wire.AlbaJobId
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.wake.PhraseOutcome
import com.letta.mobile.data.voice.wake.WakeWordHit
import com.letta.mobile.data.voice.wake.WakeWordSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The driver end to end over fake ports: a wake runs the lease, a direct answer and the follow-up window for real. */
@OptIn(ExperimentalCoroutinesApi::class)
class HandsFreeDriverTest {
    private val device = AlbaDeviceId("dphone000001")
    private val format = AudioFrameFormat(sampleRateHz = 16_000, frameSamples = 1_280)

    private class FakeMic(override val format: AudioFrameFormat) : AudioFrameSource {
        val frames = Channel<ShortArray>(Channel.UNLIMITED)
        var opened = 0
        var closed = false
        override fun frames(): Flow<AudioFrame> = flow {
            opened += 1
            var position = 0L
            try {
                for (samples in frames) {
                    emit(AudioFrame(samples, SamplePosition(position)))
                    position += samples.size
                }
            } finally {
                closed = true
            }
        }
    }

    private class FakeWake : WakeWordSession {
        var closed = false
        var hitOnNext = false
        override suspend fun setPhrases(phrases: List<WakePhrase>): List<PhraseOutcome> = emptyList()
        override fun process(frame: AudioFrame): WakeWordHit? = null
        override fun reset() = Unit
        override fun close() { closed = true }
    }

    private class FakePlayer : AudioPlayer {
        val played = mutableListOf<Int>()
        override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) {
            chunks.collect { played += it.samples.size }
        }
    }

    private class NoCalls : AlbaCallConnector {
        override suspend fun connect(query: List<Pair<String, String>>): AlbaCallSocket = error("no call expected")
    }

    private class Rig(scope: TestScope, val sidecar: FakeSidecar, device: AlbaDeviceId, format: AudioFrameFormat) {
        val mic = FakeMic(format)
        val wake = FakeWake()
        val player = FakePlayer()
        val chimes = mutableListOf<String>()
        val driver = HandsFreeDriver(
            scope.backgroundScope, sidecar, device,
            HandsFreeAudio(mic, { wake }, player),
            CallPorts(NoCalls(), { error("no decoder") }, { error("no encoder") }),
            HandsFreeOptions(chime = AlbaChime { chimes += it.name }),
        )

        fun speak(frames: Int, level: Short = 4_000) = repeat(frames) { mic.frames.trySend(ShortArray(1_280) { level }) }

        fun quiet(frames: Int) = repeat(frames) { mic.frames.trySend(ShortArray(1_280)) }
    }

    private fun silentWav(): Flow<AlbaSpeechPart> = flow {
        emit(AlbaSpeechPart.Started(com.letta.mobile.data.voice.alba.client.AlbaSpeechStart(10, false)))
        emit(AlbaSpeechPart.Audio(PcmChunk(ShortArray(480), PcmFormat(24_000, 1))))
    }

    @Test
    fun armingOpensTheMicrophoneTheWakeEngineAndTakesTheLease() = runTest {
        val rig = Rig(this, FakeSidecar(), device, format)
        rig.driver.arm()
        runCurrent()
        rig.quiet(1)
        runCurrent()
        assertEquals(1, rig.mic.opened)
        assertEquals(device, rig.sidecar.lease.owner)
        assertEquals(1, rig.driver.state.value.epoch?.value)
    }

    @Test
    fun anEngineThatCannotOpenTurnsHandsFreeOffWithANotice() = runTest {
        val sidecar = FakeSidecar()
        val mic = FakeMic(format)
        val driver = HandsFreeDriver(
            backgroundScope, sidecar, device, HandsFreeAudio(mic, { null }, FakePlayer()),
            CallPorts(NoCalls(), { error("x") }, { error("x") }),
        )
        driver.arm()
        runCurrent()
        assertEquals(HandsFreeMode.OFF, driver.state.value.mode)
        assertEquals(HandsFreeNotice.ARM_FAILED, driver.state.value.notice)
        assertEquals(0, mic.opened)
    }

    @Test
    fun anUnreachableSidecarWhileArmingSignalsTheFallback() = runTest {
        val sidecar = FakeSidecar().apply { leaseFailure = AlbaException(AlbaFailure.UNREACHABLE) }
        val rig = Rig(this, sidecar, device, format)
        val fallbacks = mutableListOf<AlbaFallbackReason>()
        backgroundScope.launch { rig.driver.fallbacks.collect { fallbacks += it.reason } }
        runCurrent()
        rig.driver.arm()
        runCurrent()
        rig.quiet(1)
        runCurrent()
        assertEquals(listOf(AlbaFallbackReason.SIDECAR_UNREACHABLE), fallbacks)
        assertEquals(HandsFreeMode.OFF, rig.driver.state.value.mode)
    }

    @Test
    fun tapToAskCapturesTriagesAndSpeaksTheAckAndTheStreamedAnswerThenOpensTheFollowUpWindow() = runTest {
        val sidecar = FakeSidecar().apply {
            triage = { TriageResponse(route = "direct", why = "lookup", transcript = AlbaText("hi"), lease = TriageLease(LeaseEpoch(1)), job = AlbaJobId("j7"), ack = "One sec.") }
            speech = { silentWav() }
            jobSpeech = silentWav()
        }
        val rig = Rig(this, sidecar, device, format)
        rig.driver.arm()
        runCurrent()
        rig.quiet(1)
        runCurrent()
        rig.driver.tapToAsk(takeover = true)
        runCurrent()
        rig.speak(6)
        runCurrent()
        rig.quiet(14)
        runCurrent()
        assertEquals(1, sidecar.triaged.size, "one triage for the one utterance")
        assertEquals(HandsFreeMode.FOLLOWUP, rig.driver.state.value.mode)
        assertTrue(rig.player.played.isNotEmpty(), "the answer's audio reached the player")
        assertEquals(listOf("One sec."), sidecar.spoken, "the ack is spoken through /hf/tts")
        assertTrue(rig.chimes.contains("UP"))
    }

    @Test
    fun aDirectAnswerThatIsAlreadyStreamingSkipsTheAck() = runTest {
        val sidecar = FakeSidecar().apply {
            triage = { TriageResponse(route = "direct", why = "lookup", lease = TriageLease(LeaseEpoch(1)), job = AlbaJobId("j7"), ack = "One sec.") }
            jobSpeech = silentWav()
        }
        val rig = Rig(this, sidecar, device, format)
        rig.driver.arm()
        runCurrent()
        rig.quiet(1)
        runCurrent()
        rig.driver.tapToAsk()
        runCurrent()
        rig.speak(6)
        rig.quiet(14)
        runCurrent()
        assertTrue(sidecar.spoken.isEmpty(), "no ack when the answer is already arriving")
    }

    @Test
    fun aQuickActionIsAppliedByTheDeviceAndItsSentenceIsSpoken() = runTest {
        val applied = mutableListOf<String>()
        val sidecar = FakeSidecar().apply {
            triage = {
                TriageResponse(
                    route = "direct", why = "quick_action", lease = TriageLease(LeaseEpoch(1)), ack = "Timer set.",
                    action = com.letta.mobile.data.voice.alba.wire.QuickAction(type = "action.set", kind = "timer", label = "pasta timer"),
                )
            }
            speech = { silentWav() }
        }
        val mic = FakeMic(format)
        val player = FakePlayer()
        val driver = HandsFreeDriver(
            backgroundScope, sidecar, device, HandsFreeAudio(mic, { FakeWake() }, player),
            CallPorts(NoCalls(), { error("x") }, { error("x") }),
            HandsFreeOptions(quickActions = AlbaQuickActions { applied += it.label.orEmpty(); "Your pasta timer is set." }),
        )
        driver.arm()
        runCurrent()
        mic.frames.trySend(ShortArray(1_280))
        runCurrent()
        driver.tapToAsk()
        runCurrent()
        repeat(6) { mic.frames.trySend(ShortArray(1_280) { 4_000 }) }
        repeat(14) { mic.frames.trySend(ShortArray(1_280)) }
        runCurrent()
        assertEquals(listOf("pasta timer"), applied)
        assertEquals(listOf("Your pasta timer is set."), sidecar.spoken)
    }

    @Test
    fun aDeniedTurnUploadsNothingAndSpeaksNothing() = runTest {
        val sidecar = FakeSidecar()
        val rig = Rig(this, sidecar, device, format)
        rig.driver.arm()
        runCurrent()
        rig.quiet(1)
        runCurrent()
        sidecar.lease.owner = AlbaDeviceId("dtablet00002")
        sidecar.lease.epoch = 2
        rig.driver.tapToAsk(takeover = false)
        runCurrent()
        rig.speak(6)
        rig.quiet(14)
        runCurrent()
        assertTrue(sidecar.triaged.isEmpty())
        assertTrue(sidecar.partials.isEmpty())
        assertTrue(rig.player.played.isEmpty())
    }

    @Test
    fun disarmingReleasesTheLeaseAndClosesTheMicrophone() = runTest {
        val sidecar = FakeSidecar()
        val rig = Rig(this, sidecar, device, format)
        rig.driver.arm()
        runCurrent()
        rig.quiet(1)
        runCurrent()
        rig.driver.disarm()
        runCurrent()
        assertEquals(null, sidecar.lease.owner)
        assertEquals(HandsFreeMode.OFF, rig.driver.state.value.mode)
        assertTrue(rig.wake.closed)
    }
}
