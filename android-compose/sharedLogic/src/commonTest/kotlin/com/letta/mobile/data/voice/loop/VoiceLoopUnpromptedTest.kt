package com.letta.mobile.data.voice.loop

import com.letta.mobile.data.voice.LateReplyPolicy
import com.letta.mobile.data.voice.VoiceConversationMode
import com.letta.mobile.data.voice.VoiceLoopConfig
import com.letta.mobile.data.voice.VoicePhase
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.engine.VoiceReplyEvent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A reply the agent produced without a spoken prompt (a mailbox follow-up) during a call. */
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

    @Test
    fun theDiscardPolicyNeverSpeaksIt() = runTest {
        val h = LoopHarness(this, continuous.copy(lateReplies = LateReplyPolicy.DISCARD))
        h.listening()
        h.offer()
        assertEquals(emptyList(), h.mouth.spokenTexts)
    }
}
