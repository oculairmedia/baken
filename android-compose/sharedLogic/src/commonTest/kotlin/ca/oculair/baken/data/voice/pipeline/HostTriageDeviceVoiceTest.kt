package ca.oculair.baken.data.voice.pipeline

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceTurnRef
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.endpoint.StreamingSpeechSynthesizer
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import ca.oculair.baken.data.voice.engine.VoiceCancelOutcome
import ca.oculair.baken.data.voice.host.client.turn.HostTurnException
import ca.oculair.baken.data.voice.host.client.turn.HostTurnItem
import ca.oculair.baken.data.voice.host.client.turn.HostTurnLink
import ca.oculair.baken.data.voice.host.client.turn.HostTurnRequest
import ca.oculair.baken.data.voice.host.client.turn.ReplyKind
import ca.oculair.baken.data.voice.host.client.turn.TriageRoute
import ca.oculair.baken.data.voice.host.client.turn.TurnEnd
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Who speaks a host's reply on a device with a voice of its own: the host when it sends speech, else the device. */
@OptIn(ExperimentalCoroutinesApi::class)
class HostTriageDeviceVoiceTest {
    /** A host whose frames the test sends one by one. */
    private class ManualHost : HostTurnLink {
        // overflow: test-only, a handful of frames.
        private val streams = mutableMapOf<VoiceTurnRef, Channel<HostTurnItem>>()

        fun stream(turn: VoiceTurnRef) = streams.getOrPut(turn) { Channel(Channel.UNLIMITED) }

        override fun startTurn(request: HostTurnRequest): Flow<HostTurnItem> = stream(request.turn).consumeAsFlow()

        override suspend fun cancelTurn(turn: VoiceTurnRef) = VoiceCancelOutcome.STOPPED
    }

    private class DeviceVoice : StreamingSpeechSynthesizer {
        val said = mutableListOf<String>()

        override fun stream(text: VoiceText, speed: SpeechSpeed): Flow<PcmChunk> {
            said += text.value
            return flowOf(audio(DEVICE_SAMPLES))
        }
    }

    private val host = ManualHost()
    private val device = DeviceVoice()
    private val speaker = RecordingSpeaker()
    private val first = VoiceTurnRef("voice-1")
    private val second = VoiceTurnRef("voice-2")
    private var next = 1L

    private suspend fun TestScope.open(turns: HostTurns, turn: VoiceTurnRef) {
        host.stream(turn).send(HostTurnItem.Decision(TriageRoute.ANSWER))
        turns.open(HostTurnRequest(turn, VoiceText("hi")))
        runCurrent()
    }

    /** The host says [text]; the loop, which has its words, hands it to the mouth. */
    private suspend fun TestScope.say(mouth: VoiceHostMouth, turn: VoiceTurnRef, ordinal: Int, text: String) {
        host.stream(turn).send(HostTurnItem.ReplyText(ReplyKind.ANSWER, ordinal, VoiceText(text)))
        runCurrent()
        mouth.speak(SpeechSegment(SpeechSegmentId(next++), VoiceText(text), turn = turn))
        runCurrent()
    }

    private suspend fun TestScope.finish(turn: VoiceTurnRef) {
        host.stream(turn).send(HostTurnItem.Done(TurnEnd.ANSWERED))
        host.stream(turn).close()
        runCurrent()
    }

    @Test
    fun theDeviceReadsEachSentenceAtOnceForAHostThatSendsNoSpeech() = runTest {
        val turns = HostTurns(host, backgroundScope)
        val mouth = VoiceHostMouth(turns, speaker, backgroundScope, device = device)
        open(turns, first)
        say(mouth, first, 0, "One.")
        assertEquals(listOf(DEVICE_SAMPLES), speaker.streams, "said while the host's turn is still open")
        say(mouth, first, 1, "Two.")
        finish(first)
        assertEquals(listOf("One.", "Two."), device.said)
        assertEquals(listOf(DEVICE_SAMPLES, DEVICE_SAMPLES), speaker.streams)
    }

    @Test
    fun anAnswerKeepsOneVoiceAndTheHostsIsUsedFromTheNextTurn() = runTest {
        val turns = HostTurns(host, backgroundScope)
        val mouth = VoiceHostMouth(turns, speaker, backgroundScope, device = device)
        open(turns, first)
        say(mouth, first, 0, "One.")
        host.stream(first).send(HostTurnItem.Speech(0, audio(HOST_SAMPLES)))
        say(mouth, first, 1, "Two.")
        finish(first)
        assertEquals(listOf("One.", "Two."), device.said, "late host audio does not change the voice mid-answer")

        open(turns, second)
        say(mouth, second, 0, "Three.")
        host.stream(second).send(HostTurnItem.Speech(0, audio(HOST_SAMPLES)))
        finish(second)
        assertEquals(listOf("One.", "Two."), device.said, "the host speaks for itself now")
        assertEquals(HOST_SAMPLES, speaker.streams.last())
    }

    private suspend fun TestScope.waitForAudio(): HostTurns {
        val turns = HostTurns(host, backgroundScope)
        val mouth = VoiceHostMouth(turns, speaker, backgroundScope, device = device)
        open(turns, first)
        host.stream(first).send(HostTurnItem.Speech(0, audio(HOST_SAMPLES)))
        finish(first)

        open(turns, second)
        say(mouth, second, 0, "Quiet.")
        assertEquals(emptyList(), device.said)
        return turns
    }

    @Test
    fun cancelledBeforeAudio() = runTest {
        waitForAudio().cancel(second)
        runCurrent()
        assertEquals(emptyList(), speaker.streams)
        assertEquals(emptyList(), device.said)
    }

    @Test
    fun timedOutBeforeAudio() = runTest {
        waitForAudio()
        host.stream(second).send(HostTurnItem.Done(TurnEnd.AGENT_UNAVAILABLE))
        host.stream(second).close()
        runCurrent()
        assertEquals(emptyList(), device.said, "partial words of an agent that did not answer in time stay silent")
    }

    @Test
    fun failedBeforeAudio() = runTest {
        waitForAudio()
        host.stream(second).close(HostTurnException(VoiceErrorCode.ENGINE_FAILED))
        runCurrent()
        assertEquals(emptyList(), device.said)
    }

    @Test
    fun theDeviceSaysASentenceASpeakingHostSentNoAudioFor() = runTest {
        waitForAudio()
        finish(second)
        assertEquals(listOf("Quiet."), device.said)
        assertEquals(listOf(DEVICE_SAMPLES), speaker.streams)
    }

    @Test
    fun partialAudioIsNotRepeated() = runTest {
        waitForAudio()
        repeat(2) { host.stream(second).send(HostTurnItem.Speech(0, audio(HOST_SAMPLES))) }
        runCurrent()
        host.stream(second).close(HostTurnException(VoiceErrorCode.ENGINE_FAILED))
        runCurrent()
        assertEquals(emptyList(), device.said)
    }

    private companion object {
        const val HOST_SAMPLES = 100
        const val DEVICE_SAMPLES = 7

        fun audio(samples: Int) = PcmChunk(ShortArray(samples) { 1 }, PcmFormat(24_000, 1))
    }
}
