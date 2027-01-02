package ca.oculair.baken.data.voice.output

import ca.oculair.baken.data.voice.VoiceConversationMode
import ca.oculair.baken.data.voice.VoiceLoopConfig
import ca.oculair.baken.data.voice.VoicePhase
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.loop.EngineLog
import ca.oculair.baken.data.voice.loop.FakeEar
import ca.oculair.baken.data.voice.loop.FakeMouth
import ca.oculair.baken.data.voice.loop.FakeResponder
import ca.oculair.baken.data.voice.loop.VoiceEngines
import ca.oculair.baken.data.voice.loop.VoiceLoop
import ca.oculair.baken.data.voice.loop.VoiceLoopRuntime
import ca.oculair.baken.data.voice.activation.VoiceActivationKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The microphone switch during a sentence, through the real loop: the turn the ear had open ends at
 * once with no words, so nothing is sent, the loop stops counting the person as speaking, and what
 * arrives next is still read aloud.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ListeningGateLoopTest {
    private val muted = MutableStateFlow(false)

    @Test
    fun aTurnCutShortByTheSwitchSendsNothingAndLaterRepliesAreReadAloud() = runTest {
        val log = EngineLog()
        val ear = FakeEar(log)
        val responder = FakeResponder()
        val mouth = FakeMouth(log)
        val gate = ListeningGate(ear, muted) {}
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)
        }
        val loop = VoiceLoop(
            VoiceEngines(gate, responder, mouth),
            VoiceLoopConfig(mode = VoiceConversationMode.CONTINUOUS),
            VoiceLoopRuntime(backgroundScope, StandardTestDispatcher(testScheduler), clock),
        )
        loop.activate(VoiceActivationKind.TAP)
        runCurrent()
        ear.hear(VoiceEarEvent.SpeechStarted)
        ear.hear(VoiceEarEvent.PartialTranscript(VoiceText("what is the")))
        runCurrent()
        assertTrue(loop.state.value.userSpeaking, "the person is mid-sentence")

        muted.value = true
        runCurrent()
        assertTrue(!loop.state.value.userSpeaking, "the cut-short turn is over, so the loop is not left waiting on it")
        assertEquals(0, responder.replies.size, "no message is sent for words that were cut off")

        responder.followUps.emit(VoiceText("The report is ready."))
        runCurrent()
        assertEquals(VoicePhase.SPEAKING, loop.state.value.phase, "the reply is read aloud")
        assertEquals(listOf("The report is ready."), mouth.spokenTexts)
    }
}
