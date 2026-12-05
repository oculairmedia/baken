package com.letta.mobile.data.controller.node.iroh.voice.v2.turn

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.transport.appserver.AppServerChannel
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerLoopStatus
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.data.voice.host.v2.base.VoiceTurnId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * letta-mobile-jmi80.9: a voice turn speaks its OWN run's reply. The App Server's frames are scoped to the conversation, so
 * a person typing into the same conversation while the voice turn runs produces a second run on the same scope; only the
 * run `update_loop_status` binds to the voice turn's client message id may reach the reply.
 */
internal class AppServerVoiceTurnsTest : FunSpec({
    val agent = AgentId("agent-a")
    val conversation = ConversationId("conv-1")
    val turn = VoiceTurnId("voice-6f1c")

    test("concurrent typed input in the same conversation is never spoken, its end never ends the voice turn") {
        runBlocking {
            val server = ScriptedServer()
            val voices = AppServerVoiceTurns(server, server.events, requestId = { "req-${server.sent.size}" })
            val replies = async { voices.submit(agent, conversation, turn, "what's on today").toList() }
            server.awaitInput()
            // The typed message started first: its run streams and finishes while the voice turn is queued behind it.
            server.status("run-typed" to listOf("typed-1"))
            server.text("run-typed", "Here is the answer to what you typed.")
            server.finished("run-typed")
            // The voice turn's own run.
            server.status("run-typed" to listOf("typed-1"), "run-voice" to listOf("voice-6f1c"))
            server.text("run-voice", "Today you have two meetings.")
            server.finished("run-voice")
            val got = withTimeout(5_000) { replies.await() }
            got.filterIsInstance<VoiceReply.Text>().map { it.text } shouldContainExactly listOf("Today you have two meetings.")
            got.last().shouldBeInstanceOf<VoiceReply.Finished>().failed shouldBe false
            server.sentClientMessageIds() shouldContainExactly listOf("voice-6f1c")
        }
    }

    test("typed input interleaved with the voice run's deltas stays out of the reply") {
        runBlocking {
            val server = ScriptedServer()
            val voices = AppServerVoiceTurns(server, server.events)
            val replies = async { voices.submit(agent, conversation, turn, "hello").toList() }
            server.awaitInput()
            server.status("run-voice" to listOf("voice-6f1c"), "run-typed" to listOf("typed-2"))
            server.text("run-voice", "First, ")
            server.text("run-typed", "TYPED REPLY")
            server.finished("run-typed")
            server.text("run-voice", "second.")
            server.finished("run-voice")
            val got = withTimeout(5_000) { replies.await() }
            got.filterIsInstance<VoiceReply.Text>().joinToString("") { it.text } shouldBe "First, second."
        }
    }

    test("deltas that arrive before their run is bound are held, then replayed for the own run and dropped for a foreign one") {
        runBlocking {
            val server = ScriptedServer()
            val voices = AppServerVoiceTurns(server, server.events)
            val replies = async { voices.submit(agent, conversation, turn, "hi").toList() }
            server.awaitInput()
            server.text("run-typed", "not mine")
            server.text("run-voice", "mine")
            server.status("run-typed" to listOf("typed-3"), "run-voice" to listOf("voice-6f1c"))
            server.finished("run-voice")
            val got = withTimeout(5_000) { replies.await() }
            got.filterIsInstance<VoiceReply.Text>().map { it.text } shouldContainExactly listOf("mine")
        }
    }

    test("a voice run that pauses for an approval and continues as a new run keeps speaking until it really ends") {
        runBlocking {
            val server = ScriptedServer()
            val voices = AppServerVoiceTurns(server, server.events)
            val replies = async { voices.submit(agent, conversation, turn, "run the build").toList() }
            server.awaitInput()
            server.status("run-a" to listOf("voice-6f1c"))
            server.stop("run-a", "requires_approval")
            server.status("run-a" to listOf("voice-6f1c"), "run-b" to listOf("voice-6f1c"))
            server.text("run-b", "Done, it passed.")
            server.finished("run-b")
            val got = withTimeout(5_000) { replies.await() }
            got.filterIsInstance<VoiceReply.Text>().map { it.text } shouldContainExactly listOf("Done, it passed.")
        }
    }

    test("cancelling the voice turn stops listening without touching the typed turn") {
        runBlocking {
            val server = ScriptedServer()
            val voices = AppServerVoiceTurns(server, server.events)
            val seen = CopyOnWriteArrayList<VoiceReply>()
            val first = CompletableDeferred<Unit>()
            val job = async { voices.submit(agent, conversation, turn, "long one").collect { seen += it; first.complete(Unit) } }
            server.awaitInput()
            server.status("run-voice" to listOf("voice-6f1c"))
            server.text("run-voice", "Starting.")
            withTimeout(5_000) { first.await() }
            job.cancel()
            server.text("run-voice", "after cancel")
            server.finished("run-voice")
            seen.filterIsInstance<VoiceReply.Text>().map { it.text } shouldContainExactly listOf("Starting.")
            server.aborts shouldBe 0
        }
    }
})

/** An App Server that takes one input and then plays the frames the test scripts, on the voice turn's scope. */
private class ScriptedServer : AppServerClient {
    private val runtime = AppServerRuntimeScope(agentId = "agent-a", conversationId = "conv-1")
    private val flow = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 256)
    private val inputArrived = CompletableDeferred<Unit>()
    private var seq = 0L
    val sent = CopyOnWriteArrayList<AppServerCommand.Input>()
    var aborts = 0

    override val events = flow

    suspend fun awaitInput() = withTimeout(5_000) { inputArrived.await() }

    fun sentClientMessageIds(): List<String> = sent.flatMap { input ->
        (input.payload as com.letta.mobile.data.transport.appserver.AppServerInputPayload.CreateMessage).messages.mapNotNull { it.clientMessageId }
    }

    override suspend fun inputAwaitingAcceptance(command: AppServerCommand.Input): AppServerInboundFrame.InputAccepted {
        sent += command
        inputArrived.complete(Unit)
        return AppServerInboundFrame.InputAccepted(requestId = command.requestId ?: "r", runtime = runtime, accepted = true, disposition = "queued")
    }

    suspend fun status(vararg runs: Pair<String, List<String>>) = emit(
        AppServerInboundFrame.UpdateLoopStatus(runtime, ++seq, "t", "ls-$seq", AppServerLoopStatus("PROCESSING_API_RESPONSE", clientMessageIdsByRunId = runs.toMap())),
    )

    suspend fun text(run: String, text: String) = emit(
        AppServerInboundFrame.StreamDelta(
            runtime, ++seq, "t", "sd-$seq",
            buildJsonObject {
                put("message_type", "assistant_message")
                put("run_id", run)
                put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) })
            },
        ),
    )

    suspend fun stop(run: String, reason: String) = emit(
        AppServerInboundFrame.StreamDelta(
            runtime, ++seq, "t", "sd-$seq",
            buildJsonObject {
                put("message_type", "stop_reason")
                put("run_id", run)
                put("stop_reason", reason)
            },
        ),
    )

    suspend fun finished(run: String) = emit(AppServerInboundFrame.TurnFinished(runtime, ++seq, "t", "tf-$seq", turnId = "batch-$run", stopReason = "end_turn", runId = run))

    private suspend fun emit(frame: AppServerInboundFrame) = flow.emit(AppServerReceivedFrame(AppServerChannel.Stream, frame, JsonObject(mapOf("type" to JsonPrimitive(frame.type ?: "")))))

    override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) = error("unexpected")
    override suspend fun input(command: AppServerCommand.Input): Unit = error("unexpected")
    override suspend fun sync(command: AppServerCommand.Sync) = error("unexpected")
    override suspend fun abort(command: AppServerCommand.AbortMessage): AppServerInboundFrame.AbortMessageResponse {
        aborts++
        error("unexpected")
    }
    override suspend fun adminRpc(command: AppServerCommand.AdminRpc) = error("unexpected")
    override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse): Unit = error("unexpected")
}
