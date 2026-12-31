package ca.oculair.baken.data.controller.node.iroh.voice.v2.decision

import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.AnswerSentences
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.BackendCallRelay
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.RelayedCallTarget
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceReply
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.voice.backend.port.BackendCall
import ca.oculair.baken.data.voice.backend.port.ToolCallId
import ca.oculair.baken.data.voice.backend.port.WriteCondition
import ca.oculair.baken.data.voice.backend.wire.BackendEndReason
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import ca.oculair.baken.data.voice.backend.wire.ToolCancelCause
import ca.oculair.baken.data.voice.backend.wire.ToolErrorCode
import ca.oculair.baken.data.voice.host.v2.base.VoiceAgentId
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.data.voice.host.v2.live.ItemPhase
import ca.oculair.baken.data.voice.host.v2.turn.VoiceDecisionModel
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgement
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgementRequest
import ca.oculair.baken.data.voice.host.v2.turn.VoiceProbability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Streamed delegated answers (contract section 7, `tools.answer_progress`): complete sentences reach the plugin as `tool.progress`
 * `phase: "answer"` chunks while the agent is still replying, the result carries only the rest, and a plugin without the
 * capability sees exactly the frames it always did.
 */
class LiveDelegationAnswerProgressTest {
    private val sent = mutableListOf<BackendEvent>()
    private val rows = mutableListOf<Pair<ToolCallId, String>>()

    /** The agent's reply, driven by the test one piece at a time; a null piece finishes it (failed when [failed]). */
    private val pieces = Channel<String?>(Channel.UNLIMITED)
    private var failed = false
    private var submits = 0
    private val turns = VoiceTurns { _, _, _, _ ->
        submits++
        flow {
            while (true) {
                val piece = pieces.receive() ?: break
                emit(VoiceReply.Text(piece, reset = piece.isEmpty()))
            }
            emit(VoiceReply.Finished(failed))
        }
    }

    @Test fun resetsShareOneOutputLimit() = runTest {
        gate(answerProgress = true).modelCall(ToolCallId("delegate_1"), "lookup")
        say("a".repeat(9000) + ". ", "", "b".repeat(9000), null)
        assertEquals(16384, sent.sumOf { it.text.orEmpty().length })
    }

    private class AlwaysDelegate : VoiceDecisionModel {
        override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement =
            VoiceJudgement.Answered(request.questions.associate { it.id to VoiceProbability(0.95) })
    }

    private fun TestScope.gate(
        answerProgress: Boolean,
        judge: Boolean = false,
        send: suspend (BackendEvent) -> Unit = { sent += it },
    ) = LiveDelegationGate(
        backgroundScope,
        GateTarget(AgentId("a"), ConversationId("c"), turns) { id, phase -> rows += id to phase.wire },
        if (judge) LiveLineJudge(AlwaysDelegate(), VoiceAgentId("a"), "call-1", { true }, testScheduler.timeSource) else null,
        send,
        answerProgress,
    )

    private fun chunks(id: String) =
        sent.filter { it.callId == id && it.type == BackendEventType.TOOL_PROGRESS && it.phase == ItemPhase.ANSWER }

    private fun terminal(id: String) = sent.filter {
        it.callId == id && (it.type == BackendEventType.TOOL_RESULT || it.type == BackendEventType.TOOL_ERROR)
    }

    private fun final(item: String) = BackendEvent(
        type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = 1, itemId = item, text = "what's on in Toronto",
    )

    private suspend fun TestScope.say(vararg text: String?) {
        text.forEach { pieces.send(it) }
        runCurrent()
    }

    @Test
    fun theFirstSentenceReachesThePluginBeforeTheAgentFinishesAndNoTextIsSentTwice() = runTest {
        val gate = gate(answerProgress = true)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        runCurrent()
        say("Jazz festival ", "downtown. Starts at")
        assertEquals(listOf("Jazz festival downtown. "), chunks("delegate_1").map { it.text })
        assertTrue(terminal("delegate_1").isEmpty(), "the agent has not finished yet")
        say(" eight! Tickets are ", "free. And more", null)
        assertEquals(listOf("Jazz festival downtown. ", "Starts at eight! ", "Tickets are free. "), chunks("delegate_1").map { it.text })
        val result = terminal("delegate_1").single()
        assertEquals("And more", result.text, "the result is only what no chunk carried")
        assertEquals(
            "Jazz festival downtown. Starts at eight! Tickets are free. And more",
            chunks("delegate_1").joinToString("") { it.text!! } + result.text,
        )
        assertTrue(sent.all { it.inReplyTo == null }, "a model call's chunks and result carry no in_reply_to")
        assertEquals(listOf("checking", "ready"), rows.map { it.second })
    }

    @Test
    fun aReplyThatEndsOnAFullSentenceLeavesAnEmptyResultThatStillClosesTheCall() = runTest {
        val gate = gate(answerProgress = true)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        runCurrent()
        say("One. Two. ", null)
        assertEquals(listOf("One. Two. "), chunks("delegate_1").map { it.text })
        assertEquals("", terminal("delegate_1").single().text)
    }

    @Test
    fun aFailureAfterChunksClosesTheModelCallOnceWithAnError() = runTest {
        failed = true
        val gate = gate(answerProgress = true)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        runCurrent()
        say("First part. ", "second", null)
        assertEquals(1, chunks("delegate_1").size)
        val close = terminal("delegate_1").single()
        assertEquals(BackendEventType.TOOL_ERROR, close.type)
        assertEquals(ToolErrorCode.DELEGATION_FAILED, close.code)
    }

    @Test
    fun aTimeoutAfterChunksClosesTheCallOnceWithTheTimeoutCode() = runTest {
        val gate = gate(answerProgress = true)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        runCurrent()
        say("First part. ")
        advanceTimeBy(TIMEOUT_MS + 1)
        runCurrent()
        assertEquals(1, chunks("delegate_1").size)
        assertEquals(ToolErrorCode.DELEGATION_TIMEOUT, terminal("delegate_1").single().code)
    }

    @Test
    fun aBargeInStopsFurtherChunksAndTheRestComesOnlyInTheResult() = runTest {
        val gate = gate(answerProgress = true)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        runCurrent()
        say("Before. ")
        gate.observe(BackendEvent(type = BackendEventType.BARGE_IN, tMs = 2))
        say("After one. After two. ", "Tail", null)
        assertEquals(listOf("Before. "), chunks("delegate_1").map { it.text })
        assertEquals("After one. After two. Tail", terminal("delegate_1").single().text)
    }

    @Test
    fun thePluginsCancelForTheCallStopsFurtherChunks() = runTest {
        val gate = gate(answerProgress = true)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        runCurrent()
        say("Before. ")
        gate.observe(BackendEvent(type = BackendEventType.TOOL_CANCELLED, tMs = 2, callId = "delegate_1", cause = ToolCancelCause.DROPPED))
        say("After. ", null)
        assertEquals(1, chunks("delegate_1").size)
        assertEquals("After. ", terminal("delegate_1").single().text)
    }

    @Test
    fun cancellingTheCallStopsChunksAndSendsNoResult() = runTest {
        val gate = gate(answerProgress = true)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        runCurrent()
        say("Before. ")
        gate.cancel()
        say("After. ", null)
        assertEquals(listOf(BackendEventType.TOOL_PROGRESS), sent.map { it.type })
    }

    @Test
    fun withoutAnswerProgressTheFramesAreExactlyTodaysOneFullResult() = runTest {
        val gate = gate(answerProgress = false)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        runCurrent()
        say("One. ", "Two. ", "Three", null)
        assertEquals(listOf(BackendEventType.TOOL_RESULT), sent.map { it.type })
        assertEquals("One. Two. Three", sent.single().text)
    }

    @Test
    fun withoutAnswerProgressAFailedHostLookupStillSendsNothingOfItsOwn() = runTest {
        failed = true
        val gate = hostDelegating(answerProgress = false)
        say("One. ", null)
        assertEquals(listOf(BackendEventType.TOOL_PROGRESS), sent.map { it.type })
        assertNull(sent.single().phase, "only the lookup-started progress")
    }

    @Test
    fun aHostDelegationStreamsChunksWithItsLineAfterTheLookupStartedProgress() = runTest {
        hostDelegating(answerProgress = true)
        say("Jazz downtown. ", "Free entry. ", "Bring a chair", null)
        assertEquals(
            listOf(null, ItemPhase.ANSWER, ItemPhase.ANSWER, null),
            sent.map { it.phase },
        )
        assertEquals(LiveDelegationGate.HOST_LOOKUP_STARTED, sent.first().text)
        assertTrue(sent.all { it.callId == "host_1" && it.inReplyTo == "item-u1" })
        assertEquals("Bring a chair", terminal("host_1").single().text)
    }

    @Test
    fun aHostDelegationThatFailsAfterChunksIsClosedOnceWithAnErrorNamingItsLine() = runTest {
        failed = true
        hostDelegating(answerProgress = true)
        say("Partial. ", null)
        val close = terminal("host_1").single()
        assertEquals(BackendEventType.TOOL_ERROR, close.type)
        assertEquals("item-u1", close.inReplyTo)
        assertEquals(ToolErrorCode.DELEGATION_FAILED, close.code)
    }

    @Test
    fun aModelCallJoinedWhileTheHostStreamsClosesTheHostLookupFirstAndGetsTheWholeReplyAsDoesALateJoin() = runTest {
        val gate = hostDelegating(answerProgress = true)
        say("Jazz downtown. ")
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        say("Free entry", null)
        assertEquals(1, submits)
        assertEquals(listOf("Jazz downtown. "), chunks("host_1").map { it.text })
        val host = terminal("host_1").single()
        assertEquals("Free entry", host.text, "the started host lookup is closed with only the rest")
        assertEquals("item-u1", host.inReplyTo)
        val joined = terminal("delegate_1").single()
        assertEquals("Jazz downtown. Free entry", joined.text, "the joined call carries the one canonical full reply")
        assertNull(joined.inReplyTo)
        assertTrue(sent.indexOf(host) < sent.indexOf(joined), "the host lookup is closed before the joined call")
        gate.modelCall(ToolCallId("delegate_2"), "toronto again")
        runCurrent()
        assertEquals(joined.text, terminal("delegate_2").single().text, "a late join carries the same full reply")
        assertEquals(1, terminal("host_1").size)
    }

    @Test
    fun aModelCallJoinedBeforeAnyChunkStillClosesTheStartedHostLookupWithTheWholeReply() = runTest {
        val gate = hostDelegating(answerProgress = true)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        say("Free entry", null)
        assertEquals("Free entry", terminal("host_1").single().text)
        assertEquals("Free entry", terminal("delegate_1").single().text)
    }

    @Test
    fun aJoinedModelCallWhoseHostLookupFailsIsClosedAndSoIsTheHostLookupEachOnce() = runTest {
        failed = true
        val gate = hostDelegating(answerProgress = true)
        say("Partial. ")
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        say(null)
        val host = terminal("host_1").single()
        assertEquals(BackendEventType.TOOL_ERROR, host.type)
        assertEquals("item-u1", host.inReplyTo)
        val joined = terminal("delegate_1").single()
        assertEquals(BackendEventType.TOOL_ERROR, joined.type)
        assertNull(joined.inReplyTo)
        assertTrue(sent.indexOf(host) < sent.indexOf(joined))
    }

    @Test
    fun withoutAnswerProgressAJoinedCallStillGetsTheOnlyAnswerAndTheHostSendsNothingOfItsOwn() = runTest {
        val gate = hostDelegating(answerProgress = false)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        say("One. ", "Two", null)
        assertTrue(terminal("host_1").isEmpty())
        assertEquals("One. Two", terminal("delegate_1").single().text)
    }

    @Test
    fun aChunkStillWaitingForTheBackendsWriteOrderIsDroppedByABargeInAndStaysInTheResult() = runTest {
        // The backend's send waits for its write order, then enqueues only if the WriteCondition in force still admits it.
        val writeTurn = Channel<Unit>(Channel.UNLIMITED)
        lateinit var gate: LiveDelegationGate
        gate = gate(answerProgress = true) { event ->
            if (event.phase == ItemPhase.ANSWER) writeTurn.receive()
            if (kotlin.coroutines.coroutineContext[WriteCondition]?.admits() != false) sent += event
        }
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        runCurrent()
        say("Waiting. ")
        assertTrue(chunks("delegate_1").isEmpty(), "the chunk waits for the write order")
        gate.observe(BackendEvent(type = BackendEventType.BARGE_IN, tMs = 2))
        writeTurn.send(Unit)
        say("Tail", null)
        assertTrue(chunks("delegate_1").isEmpty(), "a barge-in seen before the write drops the chunk")
        assertEquals("Waiting. Tail", terminal("delegate_1").single().text, "the dropped chunk stays in the result")
    }

    @Test
    fun chunksAndResultTogetherStayInsideTheAggregateBound() = runTest {
        val gate = gate(answerProgress = true)
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        runCurrent()
        val sentence = "A".repeat(99) + ". "
        // 161 sentences leave an odd number of characters under the cap, so the cap falls inside a surrogate pair.
        repeat(161) { pieces.send(sentence) }
        say("\uD83D\uDE00".repeat(MAX_REPLY), null)
        val total = chunks("delegate_1").sumOf { it.text!!.length } + terminal("delegate_1").single().text!!.length
        assertTrue(total <= MAX_REPLY, "$total")
        assertTrue(terminal("delegate_1").single().text!!.lastOrNull()?.isHighSurrogate() != true)
    }

    @Test
    fun aBusyOrInvalidRefusalSendsNoChunk() = runTest {
        val gate = gate(answerProgress = true)
        gate.modelCall(ToolCallId("delegate_3"), " ")
        gate.modelCall(ToolCallId("delegate_1"), "toronto")
        gate.modelCall(ToolCallId("delegate_2"), "other")
        runCurrent()
        assertEquals(ToolErrorCode.BUSY, terminal("delegate_2").single().code)
        assertEquals(ToolErrorCode.INVALID_REQUEST, terminal("delegate_3").single().code)
        assertTrue(sent.none { it.phase == ItemPhase.ANSWER })
    }

    @Test
    fun sentencesEndAfterATerminatorAndItsClosersOnlyOnceWhitespaceFollows() {
        assertEquals(-1, AnswerSentences.lastEnd("No end yet", 0))
        assertEquals(-1, AnswerSentences.lastEnd("Pi is 3.14", 0), "a decimal point is not an end")
        assertEquals(-1, AnswerSentences.lastEnd("Wait.", 0), "the last sentence waits for more text or the result")
        assertEquals("He said \"go.\" ".length, AnswerSentences.lastEnd("He said \"go.\" Then", 0))
        assertEquals("One. Two? ".length, AnswerSentences.lastEnd("One. Two? Three", 0))
        assertEquals(-1, AnswerSentences.lastEnd("One. Two", 5), "nothing after the start")
    }

    @Test
    fun theRelayStreamsOnlyForACallWhoseBackendTakesAnswerChunks() = runTest {
        for (streams in listOf(true, false)) {
            val backend = RecordingCall(streams)
            val relay = BackendCallRelay(
                backend, RelayedCallTarget(VoiceCallId("call-1"), AgentId("a"), ConversationId("c"), "amphionlive"),
                backgroundScope, turns, {}, { true },
            )
            relay.fromBackend(
                BackendEvent(
                    type = BackendEventType.TOOL_CALL, tMs = 1, callId = "delegate_1", name = "delegate_to_chat",
                    arguments = JsonObject(mapOf("request" to JsonPrimitive("toronto"))),
                ),
            )
            runCurrent()
            say("One. ", "Two", null)
            val result = listOf(BackendEventType.TOOL_RESULT)
            val want = if (streams) listOf(BackendEventType.TOOL_PROGRESS) + result else result
            assertEquals(want, backend.sent.map { it.type }, "streams=$streams")
            assertEquals(if (streams) "Two" else "One. Two", backend.sent.last().text)
        }
    }

    private class RecordingCall(override val answerProgress: Boolean) : BackendCall {
        val sent = mutableListOf<BackendEvent>()
        override val extensions: Set<String> = setOf("tools")
        override val events: Flow<BackendEvent> = emptyFlow()
        override suspend fun send(event: BackendEvent) {
            sent += event
        }
        override suspend fun end(reason: BackendEndReason) = Unit
        override fun close() = Unit
    }

    /** The host's own delegation of item-u1 is under way: its lookup-started progress went out. */
    private suspend fun TestScope.hostDelegating(answerProgress: Boolean): LiveDelegationGate {
        val gate = gate(answerProgress, judge = true)
        gate.observe(BackendEvent(type = BackendEventType.USER_SPEECH_STARTED, tMs = 1, itemId = "item-u1"))
        gate.observe(final("item-u1"))
        advanceTimeBy(LiveDelegationGate.MODEL_GRACE_MS + 1)
        runCurrent()
        assertEquals(1, submits, "the host started its delegation")
        assertEquals(LiveDelegationGate.HOST_LOOKUP_STARTED, sent.single().text)
        return gate
    }

    private companion object {
        const val TIMEOUT_MS = 60_000L
        const val MAX_REPLY = 16_384
    }
}
