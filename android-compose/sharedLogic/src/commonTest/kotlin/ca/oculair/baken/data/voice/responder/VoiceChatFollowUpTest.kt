package ca.oculair.baken.data.voice.responder

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceUtterance
import ca.oculair.baken.data.voice.engine.VoiceReplyEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** A scripted session for follow-up tests: sends get ids f1, f2, ... */
private class FollowUpSession(rows: List<VoiceChatRow> = emptyList()) : VoiceChatSession {
    private val mutableState = MutableStateFlow(VoiceChatState(conversation = VoiceConversationKey("conv"), rows = rows))
    private var sends = 0

    override val state: StateFlow<VoiceChatState> = mutableState
    override val focusedAgentId: String = AGENT

    override suspend fun send(text: VoiceText): SentUtterance = SentUtterance(ClientMessageId("f${++sends}"))

    override fun stopRun() = Unit

    fun update(change: VoiceChatState.() -> VoiceChatState) = mutableState.update(change)

    fun add(vararg rows: VoiceChatRow) = update { copy(rows = this.rows + rows) }

    fun replace(row: VoiceChatRow) = update { copy(rows = rows.map { if (it.key == row.key) row else it }) }

    companion object {
        const val AGENT = "agent-1"
    }
}

private val CALL_START = Instant.fromEpochMilliseconds(1_000_000)

private fun assistant(
    key: String,
    words: String,
    run: String? = "bg-$key",
    agent: String? = FollowUpSession.AGENT,
) = VoiceChatRow(
    VoiceRowKey(key),
    VoiceRowKind.ASSISTANT_TEXT,
    VoiceText(words),
    runId = run?.let(::VoiceRunId),
    agentId = agent,
)

private fun assistantAt(key: String, words: String, createdAt: Instant) = assistant(key, words).copy(createdAt = createdAt)

private fun row(key: String, kind: VoiceRowKind, words: String = "x", run: String? = null) =
    VoiceChatRow(VoiceRowKey(key), kind, VoiceText(words), runId = run?.let(::VoiceRunId))

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceChatFollowUpTest {
    private val settle = ChatReplyPolicy().followUpSettle

    private fun TestScope.listen(session: FollowUpSession, responder: VoiceChatResponder = responder(session)): MutableList<String> {
        val heard = mutableListOf<String>()
        backgroundScope.launch { responder.unprompted.collect { heard += it.value } }
        runCurrent()
        return heard
    }

    private fun responder(session: FollowUpSession) = VoiceChatResponder(session, clock = object : Clock {
        override fun now(): Instant = CALL_START
    })

    private fun TestScope.pause() {
        advanceTimeBy(settle + 1.seconds)
        runCurrent()
    }

    @Test
    fun aNewAssistantReplyIsOfferedOnceItSettles() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        session.add(assistant("m1", "The report is ready."))
        runCurrent()
        assertEquals(emptyList(), heard, "not while it may still stream")
        pause()
        assertEquals(listOf("The report is ready."), heard)
        pause()
        assertEquals(listOf("The report is ready."), heard, "offered once")
    }

    @Test
    fun aRowStillStreamingWaitsAndIsNotReplayedWhenItGrowsAfter() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        session.add(assistant("m1", "Done."))
        advanceTimeBy(settle / 2)
        session.replace(assistant("m1", "Done. All three files"))
        advanceTimeBy(settle / 2 + 0.1.seconds)
        runCurrent()
        assertEquals(emptyList(), heard)
        pause()
        assertEquals(listOf("Done. All three files"), heard)
        session.replace(assistant("m1", "Done. All three files were merged."))
        pause()
        assertEquals(1, heard.size, "a row is admitted once per id")
    }

    @Test
    fun aRowFollowedByALaterRowIsCompleteAtOnce() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        session.add(assistant("m1", "First result."))
        session.add(row("t1", VoiceRowKind.OTHER, run = "bg-m1"))
        runCurrent()
        assertEquals(listOf("First result."), heard)
    }

    @Test
    fun onlyTheFirstSentencesAreSpoken() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        val long = "The deploy finished. Tests are green. " + "Here is a very long breakdown of every step. ".repeat(20)
        session.add(assistant("m1", long))
        pause()
        assertEquals(listOf("The deploy finished. Tests are green."), heard)
    }

    @Test
    fun rowsPresentWhenTheCallStartedAreNeverSpoken() = runTest {
        val session = FollowUpSession(listOf(assistant("old", "Earlier answer.")))
        val heard = listen(session)
        session.replace(assistant("old", "Earlier answer, edited."))
        pause()
        assertEquals(emptyList(), heard)
    }

    @Test
    fun historyHydratedDuringTheCallIsNotSpoken() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        session.add(assistantAt("h1", "Yesterday's answer.", CALL_START - 3600.seconds))
        pause()
        assertEquals(emptyList(), heard)
        session.add(assistantAt("m2", "Fresh answer.", CALL_START + 5.seconds))
        pause()
        assertEquals(listOf("Fresh answer."), heard)
    }

    @Test
    fun toolReasoningUserErrorAndSystemNoticeRowsAreNotSpoken() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        session.add(
            row("u1", VoiceRowKind.USER, "<system-reminder>Mailbox: reply from agent-2</system-reminder>"),
            row("t1", VoiceRowKind.OTHER, "tool call"),
            row("e1", VoiceRowKind.ERROR, "boom"),
            assistant("m1", "<system-reminder>mailbox notice</system-reminder>"),
        )
        pause()
        assertEquals(emptyList(), heard)
    }

    @Test
    fun systemReminderTextIsStrippedFromASpokenReply() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        session.add(assistant("m1", "<system-reminder>ctx</system-reminder>Your build passed."))
        pause()
        assertEquals(listOf("Your build passed."), heard)
    }

    @Test
    fun anotherAgentsRowIsNotSpoken() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        session.add(assistant("m1", "Not mine.", agent = "agent-2"))
        pause()
        assertEquals(emptyList(), heard)
    }

    @Test
    fun nothingIsSpokenAfterTheConversationChanged() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        session.update { copy(conversation = VoiceConversationKey("other")) }
        session.add(assistant("m1", "Other thread."))
        pause()
        assertEquals(emptyList(), heard)
    }

    @Test
    fun theVoicePromptedRunIsNotRepeatedAndALaterRunIs() = runTest {
        val session = FollowUpSession()
        val responder = responder(session)
        val heard = listen(session, responder)
        val events = mutableListOf<VoiceReplyEvent>()
        backgroundScope.launch { responder.respond(VoiceUtterance(VoiceText("check the mail"))).events.collect { events += it } }
        runCurrent()
        val sent = ClientMessageId("f1")
        val run = VoiceRunId("r1")
        // The prompted run's row lands before the session publishes its run: it must not be taken as a follow-up.
        session.add(assistant("m1", "I sent the request.", run = run.value))
        pause()
        session.update { copy(startedRuns = mapOf(sent to setOf(run)), activeRuns = setOf(run)) }
        runCurrent()
        session.update { copy(activeRuns = emptySet()) }
        runCurrent()
        assertEquals(VoiceReplyEvent.Completed, events.last())
        pause()
        assertEquals(emptyList(), heard, "the spoken reply is not replayed")
        session.add(assistant("m2", "The reply arrived: approved.", run = "mailbox-run"))
        pause()
        assertEquals(listOf("The reply arrived: approved."), heard)
    }

    @Test
    fun sentencesAreCountedAfterMarkupIsRemoved() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        session.add(assistant("m1", "[One. Two. Three.](https://example.com) Four."))
        pause()
        assertEquals(listOf("One. Two."), heard)
    }

    @Test
    fun anUnclosedReminderIsNeverSpokenAndTheTextBeforeItIs() = runTest {
        val session = FollowUpSession()
        val heard = listen(session)
        session.add(assistant("m1", "Build passed. <system-reminder>Internal note for the agent only."))
        pause()
        session.add(assistant("m2", "<skill-reminder>Only the reminder so far"))
        pause()
        assertEquals(listOf("Build passed."), heard)
    }

    @Test
    fun aReplyWhoseRunWasNeverAttributedIsNotTakenForAFollowUp() = runTest {
        val session = FollowUpSession()
        val responder = responder(session)
        val heard = listen(session, responder)
        val events = mutableListOf<VoiceReplyEvent>()
        backgroundScope.launch { responder.respond(VoiceUtterance(VoiceText("check the mail"))).events.collect { events += it } }
        runCurrent()
        val own = VoiceChatRow(VoiceRowKey("u1"), VoiceRowKind.USER, VoiceText("check the mail"), clientMessageId = ClientMessageId("f1"))
        session.add(own, assistant("m1", "Here is your answer.", run = "r1"))
        advanceTimeBy(ChatReplyPolicy().deliveryTimeout + 1.seconds)
        runCurrent()
        pause()
        session.replace(assistant("m1", "Here is your answer, in full.", run = "r1"))
        session.add(assistant("m1b", "And a second part.", run = "r1"))
        session.add(assistant("m1c", "Its run only started now.", run = "late-run"))
        pause()
        assertEquals(1, events.size, "the reply failed as unattributed")
        assertEquals(emptyList(), heard, "an unattributed reply may be the answer: never a follow-up")
        val notice = VoiceChatRow(VoiceRowKey("u2"), VoiceRowKind.USER, VoiceText("<system-reminder>Mailbox</system-reminder>"))
        session.add(notice, assistant("m2", "The mailbox reply arrived.", run = "mailbox-run"))
        pause()
        assertEquals(listOf("The mailbox reply arrived."), heard)
    }

    /**
     * The answer row and a later row are both present when attribution times out, so the very first snapshot with the
     * gate open is already one the follow-ups act on. The exclusion must arrive in that same snapshot.
     */
    @Test
    fun theTimedOutReplysAnswerIsNeverOfferedEvenWhenALaterRowIsAlreadyThere() = runTest {
        val session = FollowUpSession()
        val responder = responder(session)
        val heard = listen(session, responder)
        backgroundScope.launch { responder.respond(VoiceUtterance(VoiceText("check the mail"))).events.collect {} }
        runCurrent()
        val own = VoiceChatRow(VoiceRowKey("u1"), VoiceRowKind.USER, VoiceText("check the mail"), clientMessageId = ClientMessageId("f1"))
        session.add(own, assistant("m1", "Here is your answer.", run = "r1"), assistant("m1b", "And more.", run = "r1"))
        advanceTimeBy(ChatReplyPolicy().deliveryTimeout + 1.seconds)
        runCurrent()
        pause()
        assertEquals(emptyList(), heard, "the gate opened and the exclusion landed in one update")
    }

    @Test
    fun aFollowUpWaitsWhileAVoiceReplyIsInFlight() = runTest {
        val session = FollowUpSession()
        val responder = responder(session)
        val heard = listen(session, responder)
        backgroundScope.launch { responder.respond(VoiceUtterance(VoiceText("hi"))).events.collect { } }
        runCurrent()
        session.add(assistant("m2", "Background result.", run = "mailbox-run"))
        pause()
        assertEquals(emptyList(), heard)
        session.update { copy(startedRuns = mapOf(ClientMessageId("f1") to setOf(VoiceRunId("r1")))) }
        runCurrent()
        pause()
        assertEquals(listOf("Background result."), heard)
    }

    @Test
    fun typedRunStreamsOnlyNewWordsAndNeverReplaysHistory() = runTest {
        val session = FollowUpSession()
        session.add(assistant("old", "Already read."))
        val heard = listen(session)
        val run = VoiceRunId("typed")
        session.update { copy(startedRuns = mapOf(ClientMessageId("local") to setOf(run)), activeRuns = setOf(run)) }
        session.add(assistant("row:first", "First sentence. ", run.value))
        runCurrent()
        assertEquals(listOf("First sentence. "), heard)
        session.replace(assistant("row:first", "First sentence. Second.", run.value))
        runCurrent()
        session.update { copy(activeRuns = emptySet()) }
        pause()
        assertEquals(listOf("First sentence. ", "Second."), heard)
    }

    @Test
    fun hostKeyboardFeedExcludesSpokenFallbackAndRemoteRows() = runTest {
        val session = FollowUpSession()
        val responder = responder(session)
        val seen = mutableListOf<VoiceReplyEvent>()
        backgroundScope.launch { responder.typedOnly().collect { seen += it.event } }
        runCurrent()
        backgroundScope.launch { responder.respond(VoiceUtterance(VoiceText("ask"))).events.collect {} }
        runCurrent()
        session.update {
            copy(
                startedRuns = mapOf(ClientMessageId("f1") to setOf(VoiceRunId("fallback"))),
                rows = listOf(assistant("spoken", "Yes.", "fallback"), assistant("remote", "Yes.", "host")),
            )
        }
        pause()
        assertEquals(emptyList(), seen)
    }
}
