package ca.oculair.baken.data.voice.loop

import ca.oculair.baken.data.voice.LateReplyPolicy
import ca.oculair.baken.data.voice.VoiceConversationMode
import ca.oculair.baken.data.voice.VoiceLoopConfig
import ca.oculair.baken.data.voice.VoicePhase
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceUtterance
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.engine.VoiceReplyEvent
import ca.oculair.baken.data.voice.responder.ChatReplyPolicy
import ca.oculair.baken.data.voice.responder.ClientMessageId
import ca.oculair.baken.data.voice.responder.SentUtterance
import ca.oculair.baken.data.voice.responder.VoiceChatResponder
import ca.oculair.baken.data.voice.responder.VoiceChatRow
import ca.oculair.baken.data.voice.responder.VoiceChatSession
import ca.oculair.baken.data.voice.responder.VoiceChatState
import ca.oculair.baken.data.voice.responder.VoiceConversationKey
import ca.oculair.baken.data.voice.responder.VoiceRowKey
import ca.oculair.baken.data.voice.responder.VoiceRowKind
import ca.oculair.baken.data.voice.responder.VoiceRunId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A chat session whose rows the test sets; nothing is ever sent through it. */
internal class StaticSession : VoiceChatSession {
    val rows = MutableStateFlow(VoiceChatState(conversation = VoiceConversationKey("conv")))

    override val state: StateFlow<VoiceChatState> = rows

    override suspend fun send(text: VoiceText): SentUtterance = SentUtterance(ClientMessageId("s1"))

    override fun stopRun() = Unit
}

/** A reply the agent produced without a spoken prompt (a mailbox follow-up) during a call. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceLoopUnpromptedTest {
    private val continuous = VoiceLoopConfig(mode = VoiceConversationMode.CONTINUOUS)
    private val followUp = VoiceText("The reply arrived: approved.")

    private suspend fun LoopHarness.offer(text: VoiceText = followUp) {
        responder.followUps.emit(text)
        settle()
    }

    @Test
    fun spokenAtOnceWhileListeningAndThePersonIsQuiet() = runTest {
        val h = LoopHarness(this, continuous)
        h.listening()
        h.offer()
        assertEquals(VoicePhase.SPEAKING, h.state.phase)
        h.finishSpeech()
        assertEquals(listOf(followUp.value), h.mouth.spokenTexts)
        assertEquals(VoicePhase.LISTENING, h.state.phase)
    }

    @Test
    fun heldWhileThePersonTalksAndSpokenAtTheNextPause() = runTest {
        val h = LoopHarness(this, continuous)
        h.listening()
        h.ear.hear(VoiceEarEvent.SpeechStarted)
        h.settle()
        h.offer()
        assertEquals(emptyList(), h.mouth.spokenTexts)
        h.ear.hear(VoiceEarEvent.EndOfTurn(VoiceUtterance(VoiceText("what's next"))))
        h.settle()
        assertEquals(emptyList(), h.mouth.spokenTexts, "the person's own answer comes first")
        h.replyText(VoiceText("Next is lunch. "))
        h.reply(VoiceReplyEvent.Completed)
        h.finishSpeech()
        assertEquals(listOf("Next is lunch.", followUp.value), h.mouth.spokenTexts)
    }

    @Test
    fun heldWhileAnAnswerIsSpokenNotCuttingIt() = runTest {
        val h = LoopHarness(this, continuous)
        h.speaking(VoiceText("It is noon. "))
        h.offer()
        assertEquals(listOf("It is noon."), h.mouth.spokenTexts)
        h.reply(VoiceReplyEvent.Completed)
        h.finishSpeech()
        assertEquals(listOf("It is noon.", followUp.value), h.mouth.spokenTexts)
    }

    @Test
    fun callEndDropsAHeldFollowUpAndIgnoresLaterOnes() = runTest {
        val h = LoopHarness(this, continuous)
        h.listening()
        h.ear.hear(VoiceEarEvent.SpeechStarted)
        h.settle()
        h.offer()
        h.loop.stop()
        h.settle()
        h.offer(VoiceText("Another result."))
        h.finishSpeech()
        assertEquals(emptyList(), h.mouth.spokenTexts)
        assertEquals(VoicePhase.IDLE, h.state.phase)
    }

    @Test
    fun anInterruptStopsItLikeAnyOtherSpeech() = runTest {
        val h = LoopHarness(this, continuous)
        h.listening()
        h.offer()
        h.ear.hear(VoiceEarEvent.SpeechStarted)
        h.settle()
        assertEquals(VoicePhase.LISTENING, h.state.phase)
        assertEquals(1, h.mouth.stops)
    }

    /**
     * A reply admitted before a stop, still waiting out its settle delay, is never spoken after the
     * loop is activated again: a stop ends follow-up admission, and listening again starts it over
     * with what is in the conversation then as its baseline.
     */
    @Test
    fun aReplyAdmittedBeforeAStopIsNotSpokenAfterReactivation() = runTest {
        val h = LoopHarness(this, continuous)
        val session = StaticSession()
        h.responder.unpromptedSource = VoiceChatResponder(session).unprompted
        h.listening()
        val stale = VoiceChatRow(VoiceRowKey("m1"), VoiceRowKind.ASSISTANT_TEXT, VoiceText("Stale result."), runId = VoiceRunId("bg"))
        session.rows.value = session.rows.value.copy(rows = listOf(stale))
        h.settle()
        advanceTimeBy(1.seconds)
        h.loop.stop()
        h.settle()
        h.listening()
        advanceTimeBy(ChatReplyPolicy().followUpSettle + 1.seconds)
        h.settle()
        assertEquals(emptyList(), h.mouth.spokenTexts)
        assertEquals(VoicePhase.LISTENING, h.state.phase)
    }

    @Test
    fun theDiscardPolicyNeverSpeaksIt() = runTest {
        val h = LoopHarness(this, continuous.copy(lateReplies = LateReplyPolicy.DISCARD))
        h.listening()
        h.offer()
        assertEquals(emptyList(), h.mouth.spokenTexts)
    }
}
