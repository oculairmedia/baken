package com.letta.mobile.data.shellstate

import com.letta.mobile.data.shellstate.drafts.RecordingComposerDrafts
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.pair
import io.kotest.property.checkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CONVERSATION_KEY = "conv-1"
private val CONVERSATION = ComposerDraftConversation(CONVERSATION_KEY)
private const val ITERATIONS = 300
private const val SETTLE_MS = 60_000L
private val TEXTS = listOf("", "h", "hello", "hello there", "  ")

/** One step of a generated session: the person types, sends, the send goes out, or time passes. */
private sealed interface Step {
    data class Type(val text: String) : Step

    data object Send : Step

    data object Deliver : Step

    data class Wait(val ms: Long) : Step
}

private fun step(code: Pair<Int, Int>): Step = when (code.first % 4) {
    0 -> Step.Type(TEXTS[code.second % TEXTS.size])
    1 -> Step.Send
    2 -> Step.Deliver
    else -> Step.Wait(code.second % 400L)
}

private val scripts = Arb.list(Arb.pair(Arb.int(0..3), Arb.int(0..1_000)), 1..30)

/** The draft autosave: its debounce, its clear on send, and the generation guard against stale writes. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposerDraftAutosaveTest {
    @Test
    fun aBurstOfTypingIsOneWriteAfterTheDebounce() = runTest {
        val host = RecordingComposerDrafts()
        val autosave = ComposerDraftAutosave(host, CONVERSATION, backgroundScope)
        autosave.onTextChanged("h")
        advanceTimeBy(ComposerDraftAutosave.WRITE_DEBOUNCE_MS - 1)
        autosave.onTextChanged("hi")
        advanceTimeBy(ComposerDraftAutosave.WRITE_DEBOUNCE_MS - 1)
        runCurrent()
        assertTrue(host.writes.isEmpty(), "nothing is written while typing continues")

        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf("save $CONVERSATION hi"), host.writes)
        assertEquals("hi", host.valueOf(CONVERSATION_KEY))
    }

    @Test
    fun aDeliveredSendRemovesTheSavedDraft() = runTest {
        val host = RecordingComposerDrafts(mapOf(CONVERSATION_KEY to "hello"))
        val autosave = ComposerDraftAutosave(host, CONVERSATION, backgroundScope)
        val token = autosave.onSent()
        autosave.onSendSucceeded(token)
        settle()
        assertNull(host.valueOf(CONVERSATION_KEY))
    }

    @Test
    fun aSaveStillWaitingWhenTheDraftIsSentNeverLands() = runTest {
        val host = RecordingComposerDrafts()
        val autosave = ComposerDraftAutosave(host, CONVERSATION, backgroundScope)
        autosave.onTextChanged("hello")
        val token = autosave.onSent()
        autosave.onSendSucceeded(token)
        settle()
        assertFalse(host.writes.any { it.startsWith("save") }, "${host.writes}")
        assertNull(host.valueOf(CONVERSATION_KEY))
    }

    @Test
    fun aSendThatLandsAfterTheNextDraftStartedLeavesThatDraft() = runTest {
        val host = RecordingComposerDrafts()
        val autosave = ComposerDraftAutosave(host, CONVERSATION, backgroundScope)
        val token = autosave.onSent()
        autosave.onTextChanged("next one")
        autosave.onSendSucceeded(token)
        settle()
        assertEquals("next one", host.valueOf(CONVERSATION_KEY))
    }

    @Test
    fun aClearWinsOverASlowSaveAlreadyInFlight() = runTest {
        val host = RecordingComposerDrafts(latencyMs = 500)
        val autosave = ComposerDraftAutosave(host, CONVERSATION, backgroundScope)
        autosave.onTextChanged("hello")
        advanceTimeBy(ComposerDraftAutosave.WRITE_DEBOUNCE_MS + 1)
        runCurrent()
        autosave.clear()
        settle()
        assertEquals(listOf("save $CONVERSATION hello", "clear $CONVERSATION"), host.writes)
        assertNull(host.valueOf(CONVERSATION_KEY))
    }

    @Test
    fun onlyAnUntouchedComposerMayTakeTheSavedDraft() = runTest {
        val host = RecordingComposerDrafts(mapOf(CONVERSATION_KEY to "saved"))
        val autosave = ComposerDraftAutosave(host, CONVERSATION, backgroundScope)
        assertTrue(autosave.untouched)
        assertEquals("saved", autosave.saved())
        autosave.onTextChanged("typed")
        assertFalse(autosave.untouched)
    }

    /**
     * Over random sessions with random write latency: once everything settles, the host holds the last thing typed,
     * or nothing when the last intent was a send that went out. A cleared or sent draft never comes back, and a late
     * send never wipes the draft typed after it.
     */
    @Test
    fun theHostAlwaysEndsOnTheLatestIntent() = runTest {
        checkAll(ITERATIONS, scripts, Arb.long(0L..300L)) { script, latency ->
            val host = RecordingComposerDrafts(latencyMs = latency)
            val autosave = ComposerDraftAutosave(host, CONVERSATION, backgroundScope)
            val expected = play(autosave, script.map(::step))
            settle()
            if (expected is Expectation.Holds) assertEquals(expected.text, host.valueOf(CONVERSATION_KEY), "$script / $latency")
        }
    }

    private fun TestScope.play(autosave: ComposerDraftAutosave, steps: List<Step>): Expectation {
        val session = PlayedSession(autosave) { advanceTimeBy(it) }
        steps.forEach(session::apply)
        return session.expectation
    }

    /** Drives [autosave] one step at a time and tracks what the host should end up holding. */
    private class PlayedSession(private val autosave: ComposerDraftAutosave, private val wait: (Long) -> Unit) {
        var expectation: Expectation = Expectation.Unknown
            private set
        private var lastToken: Long? = null
        private var sentSinceTyping = false

        fun apply(step: Step) = when (step) {
            is Step.Type -> type(step.text)
            Step.Send -> send()
            Step.Deliver -> deliver()
            is Step.Wait -> wait(step.ms)
        }

        private fun type(text: String) {
            autosave.onTextChanged(text)
            expectation = Expectation.Holds(text.takeIf { it.isNotBlank() })
            sentSinceTyping = false
        }

        private fun send() {
            lastToken = autosave.onSent()
            expectation = Expectation.Unknown
            sentSinceTyping = true
        }

        private fun deliver() {
            val token = lastToken ?: return
            autosave.onSendSucceeded(token)
            if (sentSinceTyping) expectation = Expectation.Holds(null)
        }
    }

    private sealed interface Expectation {
        data object Unknown : Expectation

        data class Holds(val text: String?) : Expectation
    }

    private fun TestScope.settle() {
        advanceTimeBy(SETTLE_MS)
        runCurrent()
    }
}
