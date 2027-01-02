package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.controller.ApprovalSubmission
import ca.oculair.baken.data.controller.fanout.AppServerRuntimeEventRouter
import ca.oculair.baken.data.controller.fanout.RuntimeEventFanout
import ca.oculair.baken.data.transport.appserver.AppServerApprovalResponseDecision
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ca.oculair.baken.data.controller.capability.Capability
import ca.oculair.baken.data.controller.capability.RemoteCapabilities
import ca.oculair.baken.data.controller.extras.ExternalTool
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.extras.ExternalToolResult
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.delay
import kotlin.random.Random

internal enum class Move {
    Start, Parallel, Text, Child, Other, Call, Return, Ask, Answer, External, Finish,
    Stop, NamedStop, RefusedStop, LostStop, Blip, Disconnect, Generation, Idle, Cancel, Fail, Refuse, SlowExternal,
}

internal fun script(seed: Int): List<Move> {
    val rng = Random(seed)
    if (seed % Move.entries.size == Move.SlowExternal.ordinal) return listOf(Move.Start, Move.SlowExternal, Move.Finish, Move.Start)
    val middle = List(rng.nextInt(2, 10)) { Move.entries.random(rng) }
    return listOf(Move.Start, Move.entries[seed % Move.entries.size]) + middle + listOf(Move.Finish, Move.Return, Move.Start)
}

private class Peer(val fake: FakeAppServerClient = FakeAppServerClient()) : AppServerClient by fake {
    val trace = mutableListOf<String>()
    var abortReply = Move.Stop
    var fail = false
    override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart): AppServerInboundFrame.RuntimeStartResponse {
        trace += "start:$command"
        if (fail) error("start rejected")
        return fake.runtimeStart(command)
    }
    override suspend fun input(command: AppServerCommand.Input) {
        trace += "input:$command"
        fake.input(command)
    }
    override suspend fun abort(command: AppServerCommand.AbortMessage): AppServerInboundFrame.AbortMessageResponse {
        trace += "abort:$command"
        if (abortReply == Move.LostStop) awaitCancellation()
        return AppServerInboundFrame.AbortMessageResponse(
            requireNotNull(command.requestId), command.runtime, abortReply != Move.RefusedStop, true,
        )
    }
    override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse) {
        trace += "external:$command"
    }
    override suspend fun sync(command: AppServerCommand.Sync): AppServerInboundFrame.SyncResponse {
        trace += "sync:$command"
        return fake.sync(command)
    }
    override suspend fun adminRpc(command: AppServerCommand.AdminRpc): AppServerInboundFrame.AdminRpcResponse {
        trace += "admin:$command"
        return fake.adminRpc(command)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.replay(steps: List<Move>): List<String> = coroutineScope {
    val session = ReplaySession(this@replay, this)
    steps.forEachIndexed(session::step)
    session.close()
    val trace = session.trace
    val idsSeen = mutableMapOf<String, Int>()
    trace.map { line -> randomId.replace(line) { "id-${idsSeen.getOrPut(it.value) { idsSeen.size }}" } }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class ReplaySession(private val test: TestScope, private val parent: CoroutineScope) {
    private val peer = Peer()
    val trace = peer.trace
    val router = AppServerRuntimeEventRouter(fanout = RuntimeEventFanout()).also { it.attach(parent, peer.events) }
    var generation = 1L
    var serial = 0
    val ids = { "request-${++serial}" }
    val clock = { test.testScheduler.currentTime }
    val engine = AppServerTurnEngine(
        peer, requestIdFactory = ids, nowMs = clock, eventRouter = router,
        connectionGenerationProvider = { generation }, turnIdleTimeoutMs = 60000, terminalSettleQuietMs = 5,
        autoAllowApprovals = false, queueHygieneScope = parent, externalToolRegistry = slowRegistry,
    )
    val runtime = AppServerTurnEngineTest.runtime
    val active = mutableMapOf<String, Int>()
    val jobs = mutableMapOf<Int, Job>()
    val terminals = mutableSetOf<Int>()
    val others = mutableListOf<Job>()
    fun start(id: Int, conversation: String) {
        val command = AppServerTurnEngineTest.command.copy(
            conversationId = ConversationId(conversation), input = TurnInput.UserMessage(localMessageId = "m$id", text = "input$id"),
        )
        jobs[id] = parent.launch {
            try {
                engine.runTurn(command).collect { draft ->
                    trace += "$id:${draft.runId}:${draft.payload}"
                    val status = (draft.payload as? RuntimeEventPayload.RunLifecycleChanged)?.status
                    check(id !in terminals) { "post-terminal draft $draft" }
                    if (status == RuntimeRunStatus.Started) check(active.put(conversation, id) == null)
                    if (status in listOf(RuntimeRunStatus.Failed, RuntimeRunStatus.Cancelled, RuntimeRunStatus.Completed)) {
                        terminals += id
                        active.remove(conversation, id)
                    }
                    check(draft.runId?.value !in setOf("child", "other")) { "foreign draft $draft" }
                }
                check(active[conversation] != id) { "unfinished $id" }
                trace += "closed:$id"
            } catch (e: CancellationException) {
                trace += "cancelled:$id"
            } catch (e: IllegalStateException) {
                if (e.message?.contains("active", true) != true) throw e
                trace += "exception:$id:${e.javaClass.simpleName}:${e.message}"
            } finally {
                active.remove(conversation, id)
            }
        }
    }
    fun step(index: Int, move: Move) {
        trace += "step:$index:$move"
        val parallel = active["parallel"]
        when (move) {
            Move.Start -> start(index, runtime.conversationId)
            Move.Parallel -> start(index, "parallel")
            Move.Fail, Move.Refuse -> unavailable(index, move)
            Move.Text, Move.Child, Move.Other, Move.Call, Move.Return, Move.Finish -> frame(index, move)
            Move.Ask -> peer.fake.emit(AppServerInboundFrame.ControlRequest(
                requestId = "approval", agentId = runtime.agentId, conversationId = runtime.conversationId,
                request = buildJsonObject {
                    put("subtype", "can_use_tool")
                    put("tool_name", "search")
                    put("tool_call_id", "call")
                    put("input", buildJsonObject {})
                },
            ))
            Move.Answer -> others += parent.launch {
                val reply = ApprovalSubmission(runtime, "approval", AppServerApprovalResponseDecision.Allow(message = "ok"))
                engine.submitApprovalResponse(reply)
            }
            Move.SlowExternal -> peer.fake.emit(AppServerInboundFrame.ExternalToolCallRequest(
                requestId = "slow", runtime = runtime, toolCallId = "slow-call", toolName = "slow", input = buildJsonObject {},
            ))
            Move.External -> peer.fake.emit(AppServerInboundFrame.ExternalToolCallRequest(
                requestId = "external", runtime = runtime, toolCallId = "ext", toolName = "unknown", input = buildJsonObject {},
            ))
            Move.Stop, Move.NamedStop, Move.RefusedStop, Move.LostStop -> {
                peer.abortReply = move
                others += parent.launch {
                    val run = "own".takeIf { move == Move.NamedStop }
                    engine.abort(runtime, run)
                }
                test.runCurrent()
                check(active["parallel"] == parallel)
                peer.abortReply = Move.Stop
            }
            Move.Blip, Move.Disconnect -> {
                router.interruptSession("offline")
                test.runCurrent()
                test.advanceTimeBy(SESSION_RECONNECT_GRACE_MS + if (move == Move.Blip) -1 else 1)
                router.restoreSession()
            }
            Move.Generation -> generation++
            Move.Idle -> test.advanceTimeBy(60001)
            Move.Cancel -> active[runtime.conversationId]?.let { jobs[it]?.cancel() }
        }
        test.runCurrent()
        if (move == Move.Finish) test.advanceTimeBy(6)
        test.runCurrent()
        trace += "active:$active"
    }
    private fun frame(index: Int, move: Move) {
        val seq = listOf(1L, 1L, 5L, 3L)[index % 4]
        fun emit(type: String, run: String = "own", scope: AppServerRuntimeScope = runtime, tool: String? = null) {
            peer.fake.emit(streamDelta(type, run, scope, toolCallId = tool, key = "event-$index").copy(
                eventSeq = seq, subagentId = if (move == Move.Child) "child" else null,
            ))
        }
        when (move) {
            Move.Text -> emit("assistant_message")
            Move.Child -> emit("assistant_message", "child")
            Move.Other -> emit("assistant_message", "other", AppServerRuntimeScope(runtime.agentId, "elsewhere"))
            Move.Call -> emit("client_tool_start", tool = "call")
            Move.Return -> emit("client_tool_end", tool = "call")
            Move.Finish -> emit("stop_reason")
            else -> error("Not a frame: $move")
        }
    }

    private fun unavailable(index: Int, move: Move) {
        peer.fail = move == Move.Fail
        val refusal = buildJsonObject { put("error", "placement denied") }
        engine.placementRefusal = { if (move == Move.Refuse) refusal else null }
        start(index, "unavailable-$index")
        test.runCurrent()
        peer.fail = false
        engine.placementRefusal = { null }
    }

    fun close() {
        others.forEach { it.cancel() }
        jobs.values.forEach { it.cancel(); test.runCurrent() }
        test.runCurrent()
        test.advanceTimeBy(30)
        test.runCurrent()
        router.detach()
        test.runCurrent()
    }
}

private val randomId = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

private object DelayedTool : ExternalTool {
    override val name = "slow"
    override val description = "Completes after the settle window"
    override val inputSchema: JsonObject? = null
    override val capability = Capability.SlimAgents
    override suspend fun invoke(input: JsonObject, agentId: String?): ExternalToolResult {
        delay(20L)
        return ExternalToolResult.Success("late")
    }
}

private val slowRegistry = ExternalToolRegistry(tools = listOf(DelayedTool), capabilities = RemoteCapabilities(slimAgents = true))
