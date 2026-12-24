package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.feed.FeedJournalStore
import ca.oculair.baken.data.controller.node.iroh.feed.JournalKey
import ca.oculair.baken.data.feed.wire.FeedDelta
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RunId
import ca.oculair.baken.data.runtime.LoopPhase
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** A viewer of the conversation's feed that records every frame written to it. */
internal class ServerStartedTurnViewer(override val connectionId: String) : ViewerHandle {
    val allFrames = mutableListOf<String>()
    private var offset = 0
    private val terminals = mutableSetOf<String>()
    private val lifecycleKeys = mutableSetOf<String>()
    private var active: String? = null
    val frames: MutableList<String> get() = object : AbstractMutableList<String>() {
        private val deltas = allFrames.drop(offset).filter { it.wire().text("type") == "stream_delta" }
        override val size get() = deltas.size
        override fun get(index: Int) = deltas[index]
        override fun clear() { offset = allFrames.size }
        override fun removeAt(index: Int): String = error("capture is read-only")
        override fun set(index: Int, element: String): String = error("capture is read-only")
        override fun add(index: Int, element: String) = error("capture is read-only")
    }

    private fun String.wire() = Json.parseToJsonElement(this).jsonObject

    override suspend fun writeFrame(frame: String): Boolean {
        val event = frame.wire()
        allFrames += frame
        check("subagent_id" !in event)
        if (event.text("type") != "stream_delta") check(lifecycleKeys.add(event.getValue("idempotency_key").toString()))
        when (event.text("type")) {
            "update_loop_status" -> (event["loop_status"] as JsonObject).text("turn_id")?.let { active = it }
            "turn_finished" -> check(terminals.add(requireNotNull(event.text("turn_id"))))
            "stream_delta" -> if (active in terminals) {
                check(event.getValue("delta").jsonObject.text("message_type") == "user_message")
                active = null
            }
        }
        return true
    }
}

/** A node's turn host, its feed journal and the App Server frames its standing server-started relay reads. */
internal class ServerStartedTurnNode(
    val host: NodeTurnHost,
    val journal: FeedJournalStore,
    val frames: MutableSharedFlow<AppServerReceivedFrame>,
) {
    var nowMs = 0L
    var syncs = 0
    var pending: AppServerReceivedFrame? = null
    var snapshot: AppServerReceivedFrame? = null
    val responses = mutableListOf<String>()

    fun serveSync() {
        host.lifecycle.requestSync = {
            syncs++
            snapshot?.let { status ->
                pending?.let { frames.emit(ServerStartedTurnFixtures.onWire(it)) }
                frames.emit(ServerStartedTurnFixtures.onWire(status))
                val reply = buildJsonObject {
                    put("type", JsonPrimitive("sync_response"))
                    put("runtime", status.raw.getValue("runtime"))
                    put("request_id", JsonPrimitive("fixture-sync-$syncs"))
                    put("success", JsonPrimitive(true))
                }
                val ack = AppServerProtocol.decodeFrame(reply.toString(), AppServerChannel.Control)
                frames.emit(ack)
                responses += requireNotNull(ack.frame.type)
            }
        }
    }
}

/** A [ServerStartedTurnNode] with its server-started relay running, delivering to [viewers]. */
internal fun TestScope.startedTurnNode(viewers: () -> Set<ViewerHandle>): ServerStartedTurnNode {
    val journal = FeedJournalStore()
    val hostScope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]))
    val host = NodeTurnHost(hostScope, journal)
    val frames = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 64)
    val node = ServerStartedTurnNode(host, journal, frames)
    // The relay's clock is virtual time plus a manual offset, so tests can age a turn with or without running its timer.
    val clock = { testScheduler.currentTime + node.nowMs }
    host.relayServerStartedTurns(frames, TurnFanoutDelivery(viewersFor = { viewers() }), nowMs = clock)
    runCurrent()
    return node
}

/** Every entry the conversation's feed journal holds. */
internal fun journalEntries(journal: FeedJournalStore): List<FeedDelta> =
    journal.page(JournalKey.of(ServerStartedTurnFixtures.AGENT, ServerStartedTurnFixtures.CONVERSATION), from = null, limit = 200).entries

/** The `message_type` of every frame this viewer was sent. */
internal fun ServerStartedTurnViewer.kinds(): List<String?> = frames.map { it.delta().text("message_type") }

/** The `message_type` of every stream delta journaled for [turn]. */
internal fun List<FeedDelta>.deltaKinds(turn: String): List<String?> =
    filter { it.turn == turn && it.kind == "stream_delta" }.map { it.payload?.text("message_type") }

/** The `delta` object of a stream_delta frame. */
internal fun String.delta(): JsonObject = AppServerProtocol.json.parseToJsonElement(this).jsonObject.getValue("delta").jsonObject

/** The string value of [key], or null when it is absent or not a primitive. */
internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/** The `type` of an App Server envelope these tests send. */
internal enum class EnvelopeType(val wire: String) {
    StreamDelta("stream_delta"),
    LoopStatus("update_loop_status"),
    TurnFinished("turn_finished"),
}

/** Why a run stopped, as the App Server's `stop_reason` says it. */
internal enum class ServerStopReason(val wire: String) {
    EndTurn("end_turn"),
    RequiresApproval("requires_approval"),
    Cancelled("cancelled"),
}

/**
 * The App Server frames the server-started turn tests share, shaped like the ones the App Server sent for
 * conversation local-conv-95806538.
 */
internal object ServerStartedTurnFixtures {
    val AGENT = AgentId("agent-c356b54a-8b37-4d53-b9d0-b43164749b6f")
    val CONVERSATION = ConversationId("local-conv-95806538")
    val RUN = RunId("local-run-1207")
    val RUNTIME_SCOPE = AppServerRuntimeScope(AGENT.value, CONVERSATION.value)
    const val REPLY = "task_42 finished; dispatching the review."
    private val RUNTIME_JSON = AppServerProtocol.json.encodeToJsonElement(AppServerRuntimeScope.serializer(), RUNTIME_SCOPE)
    private var seq = 4000L

    /** A loop status token no App Server sent yet. */
    const val FUTURE_STATUS = "SOME_FUTURE_STATUS"

    /** Slack past the bound for the relay's periodic silence check (it runs every 30 s). */
    const val SILENCE_CHECK_SLACK_MS = 60_000L

    /** One App Server frame of [type] for the conversation, in the envelope the App Server sends. */
    fun envelope(type: EnvelopeType, fields: JsonObjectBuilder.() -> Unit): String {
        seq += 1
        return buildJsonObject {
            put("type", JsonPrimitive(type.wire))
            put("runtime", RUNTIME_JSON)
            put("event_seq", JsonPrimitive(seq))
            put("emitted_at", JsonPrimitive("2026-11-26T01:23:17.050Z"))
            put("idempotency_key", JsonPrimitive("${type.wire}:$seq:k"))
            fields()
        }.toString()
    }

    /** A `stream_delta` envelope carrying [body]. */
    fun frame(body: JsonElement): String = envelope(EnvelopeType.StreamDelta) { put("delta", body) }

    /** A `stream_delta` of a child agent's task [task], carrying [body]. */
    fun subagentFrame(body: JsonElement, task: TaskRef): String = envelope(EnvelopeType.StreamDelta) {
        put("delta", body)
        put("subagent_id", JsonPrimitive(task.id))
    }

    fun delta(fields: Map<String, String>): JsonObject = JsonObject(fields.mapValues { JsonPrimitive(it.value) })

    fun assistant(text: String, run: RunId = RUN) = frame(
        delta(
            mapOf(
                "id" to "ui-msg-9310564", "date" to "2026-11-26T01:23:24.617Z", "agent_id" to AGENT.value,
                "conversation_id" to CONVERSATION.value, "message_type" to "assistant_message", "run_id" to run.value,
                "type" to "message", "content" to text,
            ),
        ),
    )

    fun stop(run: RunId, reason: ServerStopReason = ServerStopReason.EndTurn, session: AgentId? = null) = frame(
        delta(
            mapOf("message_type" to "stop_reason", "stop_reason" to reason.wire, "run_id" to run.value, "type" to "message") +
                listOfNotNull(session?.let { "session_id" to it.value }),
        ),
    )

    /** A loop status of [phase] that names [runs] as active and binds no client prompt (a turn the server started itself). */
    fun loopStatus(phase: LoopPhase, runs: List<RunId>): String = loopStatusOf(checkNotNull(phase.wire), runs)

    /** A loop status carrying [FUTURE_STATUS] for [run], a token this client does not know. */
    fun futureLoopStatus(run: RunId): String = loopStatusOf(FUTURE_STATUS, listOf(run))

    private fun loopStatusOf(wire: String, runs: List<RunId>): String = envelope(EnvelopeType.LoopStatus) {
        val active = runs.joinToString(",") { "\"${it.value}\"" }
        val lease = if (wire == "WAITING_ON_INPUT") "" else ""","turn_id":"turn-4d1c""""
        put("loop_status", Json.parseToJsonElement("""{"status":"$wire","active_run_ids":[$active]$lease}"""))
    }

    /** What the App Server says when no turn runs on the runtime: waiting for input, no active run. */
    fun idleLoopStatus(): String = loopStatus(LoopPhase.WaitingOnInput, emptyList())

    // The server allocates event_seq when sending, not when constructing a scripted response.
    fun onWire(frame: AppServerReceivedFrame): AppServerReceivedFrame =
        decode(JsonObject(frame.raw + ("event_seq" to JsonPrimitive(++seq))).toString())

    fun decode(raw: String): AppServerReceivedFrame = AppServerProtocol.decodeFrame(raw, AppServerChannel.Stream)

    fun turnFinished(run: RunId = RUN): AppServerReceivedFrame = decode(
        envelope(EnvelopeType.TurnFinished) {
            put("turn_id", JsonPrimitive("turn-4d1c"))
            put("stop_reason", JsonPrimitive(ServerStopReason.EndTurn.wire))
            put("run_id", JsonPrimitive(run.value))
        },
    )

    /** What the App Server sends for a turn it starts on a `<task-notification>`; no client input precedes it. */
    fun serverStartedTurn(): List<AppServerReceivedFrame> = listOf(
        frame(
            delta(
                mapOf(
                    "type" to "message", "id" to "user-msg-5183a9d1", "date" to "2026-11-26T01:23:17.050Z",
                    "message_type" to "user_message",
                    "content" to "<task-notification>\n<task-id>bash_796</task-id>\n<status>completed</status>\n</task-notification>",
                ),
            ),
        ),
        // /tmp/stop-p6c-cron.log:18-33: user echo, working status, reply, usage, stop, idle, terminal.
        loopStatus(LoopPhase.ProcessingResponse, listOf(RUN)),
        assistant(REPLY),
        frame(
            delta(
                mapOf(
                    "id" to "letta-msg-16120", "date" to "2026-11-26T01:23:39.968Z", "agent_id" to AGENT.value,
                    "conversation_id" to CONVERSATION.value, "message_type" to "usage_statistics", "run_id" to RUN.value,
                    "type" to "message",
                ),
            ),
        ),
        stop(RUN),
        idleLoopStatus(),
    ).map(::decode) + turnFinished()

    fun childSubagentDelta() = decode(
        subagentFrame(
            delta(mapOf("type" to "message", "message_type" to "assistant_message", "run_id" to "local-run-86")),
            TaskRef("task_43"),
        ),
    )
}

/** A background task of a child agent, as a `subagent_id` names it. */
@JvmInline
internal value class TaskRef(val id: String)
