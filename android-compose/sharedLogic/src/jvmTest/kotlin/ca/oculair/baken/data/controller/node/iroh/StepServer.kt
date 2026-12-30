package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInfoData
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.TimeSource

internal class StepServer(private val route: AppServerRuntimeScope = ROUTE) : AppServerClient by FakeNativeClient() {
    private val stream = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 32)
    override val events = stream
    override val currentConnection: AppServerClient get() = this
    override val serverInfo = MutableStateFlow<AppServerInfoData?>(
        AppServerInfoData(capabilities = buildJsonObject { put("turn_authority_v1", true) }),
    )
    val messages = CopyOnWriteArrayList<String>()
    val started = Channel<String>(Channel.UNLIMITED)
    val ended = Channel<String>(Channel.UNLIMITED)
    val aborts = Channel<AppServerCommand.AbortMessage>(Channel.UNLIMITED)
    val nextDelay = kotlinx.coroutines.CompletableDeferred<kotlin.time.Duration>()
    private var terminal: TimeSource.Monotonic.ValueTimeMark? = null
    private var currentRun = ""
    private var messageId = ""
    private val sequence = AtomicInteger()

    override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) =
        AppServerInboundFrame.RuntimeStartResponse(requestId = command.requestId, runtime = route, success = true)

    override suspend fun sync(command: AppServerCommand.Sync) =
        AppServerInboundFrame.SyncResponse(checkNotNull(command.requestId), command.runtime, true)

    override suspend fun input(command: AppServerCommand.Input) {
        accept(command)
    }

    override suspend fun inputAwaitingAcceptance(command: AppServerCommand.Input): AppServerInboundFrame.InputAccepted {
        accept(command)
        return AppServerInboundFrame.InputAccepted(checkNotNull(command.requestId), command.runtime, true, "started")
    }

    private fun accept(command: AppServerCommand.Input) {
        val message = (command.payload as AppServerInputPayload.CreateMessage).messages.single()
        messageId = checkNotNull(message.clientMessageId)
        val text = message.content.jsonPrimitive.content
        messages += text
        terminal?.let { nextDelay.complete(it.elapsedNow()) }
        started.trySend(text)
    }

    suspend fun step(index: Int, turn: AppServerTurnId = FIRST_TURN) {
        currentRun = "run-$index"
        report(turn, "EXECUTING_CLIENT_SIDE_TOOL")
    }

    suspend fun quiet() = report(FIRST_TURN, "WAITING_FOR_API_RESPONSE")

    private suspend fun report(turn: AppServerTurnId, status: String) {
        frame("update_loop_status", """"loop_status":{"status":"$status","turn_id":"${turn.value}",
            "active_run_ids":["$currentRun"],"client_message_ids_by_run_id":{"$currentRun":["$messageId"]}}""")
    }

    override suspend fun abort(command: AppServerCommand.AbortMessage): AppServerInboundFrame.AbortMessageResponse {
        aborts.send(command)
        val stopped = command.turnId == AppServerTurnId("T") || command.turnId == null && command.runId == currentRun
        if (stopped) finish("cancelled")
        return AppServerInboundFrame.AbortMessageResponse(command.requestId.orEmpty(), command.runtime, stopped, true)
    }

    suspend fun answer(text: String) {
        frame("stream_delta", """"delta":{"message_type":"assistant_message","content":"$text","run_id":"$currentRun"}""")
    }

    suspend fun finish(reason: String) {
        terminal = TimeSource.Monotonic.markNow()
        frame("turn_finished", """"turn_id":"T","run_id":"$currentRun","stop_reason":"$reason"""")
        ended.send(reason)
    }

    private suspend fun frame(type: String, fields: String) {
        val seq = sequence.incrementAndGet()
        stream.emit(AppServerProtocol.decodeFrame(
            """{"type":"$type","runtime":{"agent_id":"${route.agentId}","conversation_id":"${route.conversationId}"},
                "event_seq":$seq,"emitted_at":"2026-12-24T00:00:00Z","idempotency_key":"frame-$seq",$fields}""",
            AppServerChannel.Stream,
        ))
    }
}

private val FIRST_TURN = AppServerTurnId("T")
internal val ROUTE = AppServerRuntimeScope("agent-a", "local-conv-a")
