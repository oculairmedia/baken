package ca.oculair.baken.data.controller.node.iroh.voice.v2.turn

import ca.oculair.baken.data.controller.node.iroh.voice.v2.decision.LiveDelegationGate
import ca.oculair.baken.data.controller.node.iroh.voice.v2.decision.LiveLineJudge
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.BackendCallRelay
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.RelayedCallTarget
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerLoopStatus
import ca.oculair.baken.data.transport.appserver.AppServerQueueRemoval
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import ca.oculair.baken.data.voice.backend.legacy.FakeBackendCall
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import ca.oculair.baken.data.voice.host.v2.base.VoiceAgentId
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.data.voice.host.v2.base.VoiceTurnId
import ca.oculair.baken.data.voice.host.v2.turn.VoiceDecisionModel
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgement
import ca.oculair.baken.data.voice.host.v2.turn.VoiceJudgementRequest
import ca.oculair.baken.data.voice.host.v2.turn.VoiceProbability
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A voice turn hears only its own turn. A finished call's journal entry is a turn of the same conversation (letta-code 0.34.70
 * has no other way to file it), so a voice request made while that turn still runs, a quick redial's delegation, must not take
 * the journal's "Noted." as its answer or end on the journal's `turn_finished`. The App Server says which turn is whose:
 * `input_accepted` (by `request_id`), `update_queue` removals and `loop_status.client_message_ids_by_run_id` (by
 * `client_message_id`), and the `run_id` on every delta and on `turn_finished`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppServerVoiceTurnsTest {
    /**
     * The App Server: [ahead] (frames already on the socket), the input's acknowledgement and then [script] arrive on [events]
     * in socket order, as on the real socket.
     */
    private class Server(
        private val disposition: String,
        private val ahead: List<AppServerInboundFrame> = emptyList(),
        private val script: (String) -> List<AppServerInboundFrame>,
    ) : AppServerClient {
        override val events = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 64)
        var beforeAck: suspend (String) -> Unit = {}
        val inputs = CopyOnWriteArrayList<String>()
        val aborts = CopyOnWriteArrayList<AppServerCommand.AbortMessage>()
        val removed = CopyOnWriteArrayList<String>()

        override suspend fun inputAwaitingAcceptance(command: AppServerCommand.Input): AppServerInboundFrame.InputAccepted {
            val requestId = requireNotNull(command.requestId)
            val ack = AppServerInboundFrame.InputAccepted(requestId, command.runtime, true, disposition)
            ahead.forEach { emit(it) }
            val message = (command.payload as AppServerInputPayload.CreateMessage).messages.single()
            inputs += requireNotNull(message.clientMessageId)
            beforeAck(requestId)
            emit(ack)
            script(requireNotNull(message.clientMessageId)).forEach { emit(it) }
            return ack
        }

        override suspend fun abort(command: AppServerCommand.AbortMessage): AppServerInboundFrame.AbortMessageResponse {
            aborts += command
            return AppServerInboundFrame.AbortMessageResponse(command.requestId.orEmpty(), command.runtime, true, true)
        }

        override suspend fun removeQueueItem(command: AppServerCommand.RemoveQueueItem): AppServerInboundFrame.RemoveQueueItemResponse {
            removed += command.itemId
            return AppServerInboundFrame.RemoveQueueItemResponse(command.requestId, true, command.itemId)
        }

        suspend fun emit(frame: AppServerInboundFrame) =
            events.emit(AppServerReceivedFrame(AppServerChannel.Stream, frame, JsonObject(emptyMap())))

        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) = error("unused")
        override suspend fun input(command: AppServerCommand.Input): Unit = error("unused")
        override suspend fun sync(command: AppServerCommand.Sync) = error("unused")
        override suspend fun adminRpc(command: AppServerCommand.AdminRpc) = error("unused")
        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse): Unit = error("unused")
    }

    private val runtime = AppServerRuntimeScope(agentId = AGENT, conversationId = CHAT)
    private var seq = 0L

    private fun said(run: String, text: String) = AppServerInboundFrame.StreamDelta(
        runtime, ++seq, NOW, "k$seq",
        buildJsonObject { put("message_type", "assistant_message"); put("run_id", run); put("content", text) },
    )

    private fun finished(run: String) = AppServerInboundFrame.TurnFinished(
        runtime, ++seq, NOW, "k$seq", AppServerTurnId("turn-$run"), "end_turn", run,
    )

    private fun runs(vararg mapping: Pair<String, String>) = AppServerInboundFrame.UpdateLoopStatus(
        runtime, ++seq, NOW, "k$seq",
        AppServerLoopStatus(
            "PROCESSING_API_RESPONSE", listOf(mapping.last().first),
            mapping.groupBy({ it.first }, { it.second }),
        ),
    )

    private fun dequeued(id: String) = AppServerInboundFrame.UpdateQueue(
        runtime, ++seq, NOW, "k$seq", emptyList(), listOf(AppServerQueueRemoval(id, "dequeued")),
    )

    private fun waiting(id: String, item: String) = AppServerInboundFrame.UpdateQueue(
        runtime, ++seq, NOW, "k$seq", listOf(buildJsonObject { put("id", item); put("client_message_id", id); put("kind", "message") }),
    )

    @Test
    fun updatesWaitForOwnQueuedTurnAndCannotEscapeAfterItsFinish() = runTest {
        val server = Server("queued") { emptyList() }
        val steering = VoiceSteering()
        val collecting = launch(steering) { ask(server) }
        val update = launch { assertEquals(true, steering.steer("Use tomorrow instead")) }
        runCurrent()
        server.emit(said(JOURNAL_RUN, "Noted."))
        runCurrent()
        assertEquals(listOf(DELEGATION), server.inputs.toList())
        server.emit(runs(OWN_RUN to DELEGATION))
        update.join()
        assertEquals(2, server.inputs.distinct().size)
        server.emit(dequeued(server.inputs.last()))
        server.emit(runs(OWN_RUN to server.inputs.last()))
        server.emit(finished(OWN_RUN))
        collecting.join()
        assertEquals(false, steering.steer("Too late"))
        assertEquals(2, server.inputs.size)
        assertEquals(emptyList(), server.aborts.toList())
    }

    // Reduced socket fixtures from letta-code 0.34.98: external tool continuation vs plain completion.
    @Test fun correctionOnToolContinuation() = runTest {
        assertEquals(listOf("corrected", "finished(failed=false)"), replayCorrection(tool = true))
    }

    @Test fun correctionStartsItsOwnTurn() = runTest {
        assertEquals(listOf("corrected", "finished(failed=false)"), replayCorrection(tool = false))
    }

    @Test fun newestQueuedCorrectionOwnsTheReply() = runTest {
        assertEquals(listOf("corrected", "finished(failed=false)"), replayCorrection(tool = false, twice = true))
    }

    private suspend fun kotlinx.coroutines.test.TestScope.replayCorrection(tool: Boolean, twice: Boolean = false): List<String> {
        val server = Server("queued") { emptyList() }
        val steering = VoiceSteering()
        val replies = mutableListOf<VoiceReply>()
        val collecting = launch(steering) { replies += ask(server) }
        runCurrent()
        val first = "local-run-1"
        val second = "local-run-2"
        server.emit(dequeued(DELEGATION))
        if (tool) server.emit(runs(first to DELEGATION))
        assertEquals(true, steering.steer("change"))
        if (twice) assertEquals(true, steering.steer("change again"))
        if (!tool) {
            server.emit(runs(first to DELEGATION))
            server.emit(said(first, "old"))
            server.emit(finished(first))
        }
        val updates = server.inputs.drop(1)
        updates.forEach { server.emit(dequeued(it)) }
        val owners = if (tool) server.inputs.toList() else updates
        server.emit(runs(first to DELEGATION, *owners.map { second to it }.toTypedArray()))
        server.emit(said(second, "corrected"))
        server.emit(finished(second))
        collecting.join()
        return replies.described().filter(String::isNotEmpty)
    }

    @Test fun finishBeforeCorrectionAck() = runTest { assertEquals("new", finishRace(early = true)) }
    @Test fun correctionAckBeforeFinish() = runTest { assertEquals("new", finishRace(early = false)) }

    private suspend fun kotlinx.coroutines.test.TestScope.finishRace(early: Boolean): String {
        val server = Server("started") { emptyList() }
        val steering = VoiceSteering()
        val replies = mutableListOf<VoiceReply>()
        val collecting = launch(steering) { replies += ask(server) }
        runCurrent()
        server.emit(runs(OWN_RUN to DELEGATION))
        server.emit(said(OWN_RUN, "old"))
        if (early) server.beforeAck = { server.emit(finished(OWN_RUN)) }
        steering.steer("change")
        if (!early) server.emit(finished(OWN_RUN))
        server.emit(runs("next" to server.inputs.last()))
        server.emit(said("next", "new"))
        server.emit(finished("next"))
        collecting.join()
        return replies.filterIsInstance<VoiceReply.Text>().last().text
    }

    @Test fun hangupWithdrawsTwoUpdates() = runTest {
        val server = Server("queued") { emptyList() }
        val steering = VoiceSteering()
        val collecting = launch(steering) { ask(server) }
        runCurrent()
        server.emit(runs(OWN_RUN to DELEGATION))
        repeat(2) {
            steering.steer("change")
            server.emit(waiting(server.inputs.last(), "item-$it"))
        }
        runCurrent()
        collecting.cancel()
        collecting.join()
        assertEquals(setOf("item-0", "item-1"), server.removed.toSet())
    }

    @Test fun sharedRunSurvivesStop() = runTest {
        val server = Server("started") { own -> listOf(runs(OWN_RUN to own, OWN_RUN to "chat")) }
        val steering = VoiceSteering().also { it.explicitStop = true }
        val collecting = launch(steering) { ask(server) }
        runCurrent()
        collecting.cancel()
        collecting.join()
        assertEquals(emptyList(), server.aborts.toList())
    }

    @Test fun lateOwnRunIsAborted() = runTest {
        assertEquals(listOf(OWN_RUN, "late"), lateAborts(shared = false))
    }

    @Test fun lateSharedRunSurvives() = runTest {
        assertEquals(listOf(OWN_RUN), lateAborts(shared = true))
    }

    private suspend fun kotlinx.coroutines.test.TestScope.lateAborts(shared: Boolean): List<String?> {
        val server = Server("queued") { emptyList() }
        val steering = VoiceSteering().also { it.explicitStop = true }
        val collecting = launch(steering) { ask(server) }
        runCurrent()
        server.emit(runs(OWN_RUN to DELEGATION))
        var delayed = ""
        server.beforeAck = { request -> delayed = request; kotlinx.coroutines.awaitCancellation() }
        launch { steering.steer("change") }
        runCurrent()
        collecting.cancel()
        collecting.join()
        server.emit(AppServerInboundFrame.InputAccepted(delayed, runtime, true, "started"))
        runCurrent()
        val own = "late" to server.inputs.last()
        server.emit(if (shared) runs(own, "late" to "chat") else runs(own))
        runCurrent()
        return server.aborts.map { it.runId }
    }

    @Test fun lateAcceptanceIsWithdrawn() = runTest {
        val server = Server("queued") { emptyList() }
        val steering = VoiceSteering()
        val collecting = launch(steering) { ask(server) }
        runCurrent()
        server.emit(runs(OWN_RUN to DELEGATION))
        var delayed = ""
        server.beforeAck = { request -> delayed = request; kotlinx.coroutines.awaitCancellation() }
        launch { steering.steer("change") }
        runCurrent()
        collecting.cancel()
        collecting.join()
        server.emit(AppServerInboundFrame.InputAccepted(delayed, runtime, true, "queued"))
        server.emit(waiting(server.inputs.last(), "late"))
        runCurrent()
        assertEquals(listOf("late"), server.removed.toList())
    }

    private suspend fun ask(server: Server): List<VoiceReply> =
        AppServerVoiceTurns(server, server.events).submit(AgentId(AGENT), ConversationId(CHAT), VoiceTurnId(DELEGATION), "Weather?")
            .toList()

    private fun List<VoiceReply>.described() = map { reply ->
        when (reply) {
            is VoiceReply.Text -> reply.text
            is VoiceReply.Finished -> "finished(failed=${reply.failed})"
        }
    }

    /** The redial: the delegation is queued behind the journal turn, which says "Noted." and finishes first. */
    @Test
    fun aDelegationQueuedBehindTheJournalTurnHearsOnlyItsOwnTurn() = runTest {
        val server = Server("queued") { own ->
            listOf(
                said(JOURNAL_RUN, "Noted."),
                finished(JOURNAL_RUN),
                dequeued(own),
                runs(JOURNAL_RUN to JOURNAL_ID, OWN_RUN to own),
                said(OWN_RUN, "It is sunny."),
                finished(OWN_RUN),
            )
        }
        assertEquals(listOf("It is sunny.", "finished(failed=false)"), ask(server).described())
    }

    /**
     * The journal turn's last frames were still on the socket, ahead of this input's acknowledgement, when the delegation began
     * listening; the input then started at once. Those frames are the journal's, not the delegation's.
     */
    @Test
    fun aJournalTurnsTrailingFramesAheadOfTheAcknowledgementAreNotTheDelegations() = runTest {
        val trailing = listOf(said(JOURNAL_RUN, "Noted."), finished(JOURNAL_RUN))
        val server = Server("started", ahead = trailing) { own ->
            listOf(runs(JOURNAL_RUN to JOURNAL_ID, OWN_RUN to own), said(OWN_RUN, "It is sunny."), finished(OWN_RUN))
        }
        assertEquals(listOf("It is sunny.", "finished(failed=false)"), ask(server).described())
    }

    /**
     * Giving up on a delegation still queued behind the journal turn must not abort the journal turn that is running: the
     * delegation's own queue item is taken out instead.
     */
    @Test
    fun cancellingADelegationStillQueuedBehindTheJournalTurnDoesNotAbortThatTurn() = runTest {
        val server = Server("queued") { own -> listOf(waiting(own, "item-7"), said(JOURNAL_RUN, "Noted.")) }
        val collecting = launch {
            AppServerVoiceTurns(server, server.events).submit(AgentId(AGENT), ConversationId(CHAT), VoiceTurnId(DELEGATION), "Weather?")
                .collect { }
        }
        runCurrent()
        collecting.cancel()
        collecting.join()
        assertEquals(emptyList(), server.aborts.toList(), "nothing of the delegation's was running")
        assertEquals(listOf("item-7"), server.removed.toList(), "its queued input is withdrawn")
    }

    /** Once its own turn is running, giving up aborts that run and no other. */
    @Test
    fun cancellingARunningDelegationAbortsItsOwnRun() = runTest {
        val server = Server("queued") { own ->
            listOf(finished(JOURNAL_RUN), dequeued(own), runs(JOURNAL_RUN to JOURNAL_ID, OWN_RUN to own), said(OWN_RUN, "It is"))
        }
        val collecting = launch {
            AppServerVoiceTurns(server, server.events).submit(AgentId(AGENT), ConversationId(CHAT), VoiceTurnId(DELEGATION), "Weather?")
                .collect { }
        }
        runCurrent()
        collecting.cancel()
        collecting.join()
        assertEquals(listOf(OWN_RUN), server.aborts.map { it.runId })
    }

    /**
     * The host's own delegation (Jev judged the line to need the agent; contract section 7) runs its agent turn through the same
     * voice turns: made while the last call's journal turn still runs, the `host_` result the plugin gets is the delegation's own
     * answer, not the journal's "Noted.".
     */
    @Test
    fun aHostDelegationMadeWhileTheJournalTurnRunsIsAnsweredWithItsOwnTurn() = runTest {
        val server = Server("queued") { own ->
            listOf(
                said(JOURNAL_RUN, "Noted."),
                finished(JOURNAL_RUN),
                dequeued(own),
                runs(JOURNAL_RUN to JOURNAL_ID, OWN_RUN to own),
                said(OWN_RUN, "It is sunny."),
                finished(OWN_RUN),
            )
        }
        val everyLineNeedsTheAgent = object : VoiceDecisionModel {
            override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement =
                VoiceJudgement.Answered(request.questions.associate { it.id to VoiceProbability(1.0) })
        }
        val backend = FakeBackendCall()
        val relay = BackendCallRelay(
            backend, RelayedCallTarget(VoiceCallId("call-2"), AgentId(AGENT), ConversationId(CHAT), "test"), backgroundScope,
            AppServerVoiceTurns(server, server.events), {}, { true },
            LiveLineJudge(everyLineNeedsTheAgent, VoiceAgentId(AGENT), "call-2", { true }, testScheduler.timeSource),
        )
        relay.fromBackend(BackendEvent(type = BackendEventType.USER_SPEECH_STARTED, tMs = 1, itemId = "item-u1"))
        relay.fromBackend(BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = 2, itemId = "item-u1", text = "Weather?"))
        advanceTimeBy(LiveDelegationGate.MODEL_GRACE_MS + 1)
        runCurrent()
        // The voice first hears that the lookup started, then gets the host delegation's own answer.
        assertEquals(listOf(BackendEventType.TOOL_PROGRESS, BackendEventType.TOOL_RESULT), backend.sent.map { it.type })
        assertEquals(LiveDelegationGate.HOST_LOOKUP_STARTED, backend.sent.first().text)
        val result = backend.sent.last()
        assertEquals("host_1", result.callId)
        assertEquals("It is sunny.", result.text, "the host delegation's own answer, not the journal turn's")
    }

    private companion object {
        const val AGENT = "agent"
        const val CHAT = "chat"
        const val NOW = "2026-12-11T00:00:00Z"
        const val DELEGATION = "voice-delegation-1"
        const val JOURNAL_ID = "voice-call-call-1"
        const val JOURNAL_RUN = "run-journal"
        const val OWN_RUN = "run-own"
    }
}
