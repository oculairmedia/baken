@file:OptIn(ExperimentalUuidApi::class)

package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.model.originalAttachment
import ca.oculair.baken.data.media.UiMediaAttachment
import ca.oculair.baken.data.media.OriginalImage
import ca.oculair.baken.data.timeline.retrySmallerPages
import ca.oculair.baken.data.timeline.TimelineRemotePageRequest
import ca.oculair.baken.data.timeline.TimelineRemotePageResult
import ca.oculair.baken.data.timeline.TimelineContinuation
import ca.oculair.baken.data.timeline.TimelineMessageId
import ca.oculair.baken.data.timeline.TimelinePageProgress
import ca.oculair.baken.data.timeline.TimelineRemotePageAdapter
import ca.oculair.baken.data.timeline.TimelineRemotePageProgressClassifier
import ca.oculair.baken.data.timeline.TimelineRemoteOrder
import ca.oculair.baken.data.chat.send.OutboundMessageCreate
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.ErrorMessage
import ca.oculair.baken.data.model.decodeAppServerMessageList
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.MessageCreateRequest
import ca.oculair.baken.data.runtime.AppServerRuntimeEventMapper
import ca.oculair.baken.data.runtime.toInputCommand
import ca.oculair.baken.data.runtime.TurnFailureNotices
import ca.oculair.baken.data.timeline.TimelineStreamFrame
import ca.oculair.baken.data.timeline.signals.TimelineTurnSignal
import ca.oculair.baken.data.timeline.signals.TurnSignals
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.data.timeline.TimelineTransportHttpException
import ca.oculair.baken.data.timeline.turnFailureNoticeId
import ca.oculair.baken.data.transport.WsFrameMapper
import ca.oculair.baken.data.transport.iroh.RuntimeEventServerFrameMapper
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnEngine
import ca.oculair.baken.runtime.TurnInput
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import ca.oculair.baken.runtime.ConversationId as RuntimeConversationId

/** An `admin_rpc` method name, e.g. `message.list`. */
@JvmInline
value class AppServerAdminMethod(val value: String)

/** One `admin_rpc` call answered with its `result`; throws when it failed. */
fun interface AppServerAdminCall {
    suspend fun call(method: AppServerAdminMethod, params: JsonObject): JsonElement?
}

/** What [AppServerTimelineTransport] reads from the live App Server connection. */
class AppServerTimelineConnection(
    /** Runs a turn; the App Server engine, so sends get its lease, queue and approval handling. */
    val turnEngine: TurnEngine,
    /** Every inbound frame, for the passive view of turns this client did not start. */
    val events: Flow<AppServerReceivedFrame>,
    val isConnected: Flow<Boolean>,
    val admin: AppServerAdminCall,
    /** The agent that owns a conversation; sends and the stream need it for the runtime scope. */
    val agentIdFor: suspend (ConversationId) -> AgentId,
    val backendId: BackendId = BackendId(APP_SERVER_TIMELINE_BACKEND_ID),
    val heartbeatInterval: Duration = APP_SERVER_STREAM_HEARTBEAT_MS.milliseconds,
)

/**
 * A [TimelineTransport] over the App Server protocol alone (a turn engine
 * plus `admin_rpc` reads), in commonMain so any client that holds an App Server connection can
 * drive the shared [ca.oculair.baken.data.timeline.TimelineSyncLoop] with it. The web client is the
 * first: it has no HTTP admin API, only the App Server socket (WebSocket or Iroh).
 *
 * Sends and the passive stream map runtime events to messages through the same mappers desktop's
 * App Server gateway uses ([RuntimeEventServerFrameMapper], [WsFrameMapper]), so the timeline rows
 * have the same ids and shapes on every client. While this client's own turn runs on a
 * conversation, the passive stream skips that conversation's frames: the send flow already carries
 * them, and folding both in would duplicate the reply.
 *
 * The [TimelineTransport] overrides only adapt the interface's raw ids; the work is done by the
 * typed members below them.
 */
class AppServerTimelineTransport(
    private val connection: AppServerTimelineConnection,
) : TimelineTransport {
    internal var hostClient: AppServerClient? = null
        private set

    /** The live connection supplies both input acknowledgements and queue controls. */
    constructor(connection: AppServerTimelineConnection, client: AppServerClient) : this(connection, client::inputAwaitingAcceptance) {
        hostClient = client
    }

    internal val queueEngine get() = connection.turnEngine as? ca.oculair.baken.data.runtime.AppServerTurnEngine

    private var acceptInput: (suspend (AppServerCommand.Input) -> AppServerInboundFrame.InputAccepted)? = null

    /** Adds the host's correlated input path, without acquiring a second turn lease. */
    constructor(
        connection: AppServerTimelineConnection,
        accept: suspend (AppServerCommand.Input) -> AppServerInboundFrame.InputAccepted,
    ) : this(connection) {
        acceptInput = accept
    }

    internal suspend fun followUp(conversation: ConversationId, agent: AgentId, request: MessageCreateRequest) {
        val submit = checkNotNull(acceptInput)
        val ids = sendIds(conversation, agent)
        val command = turnCommand(ids, userInput(OutboundMessageCreate.decode(request)))
        val target = AppServerRuntimeScope(agent.value, conversation.value)
        val input = command.toInputCommand(target, null).copy(requestId = ids.turnId)
        val key = ca.oculair.baken.data.runtime.TurnRuntimeKey(agent.value, conversation.value)
        if ((hostClient as? DefaultAppServerClient)?.hostQueueControls == true) {
            queueEngine?.preserveQueuedInput(key, (command.input as TurnInput.UserMessage).localMessageId)
        }
        val response = submit(input)
        check(response.runtime == target && response.requestId == input.requestId && response.accepted) {
            response.error ?: "Input not accepted"
        }
    }

    private val activeSends = MutableStateFlow<Set<ConversationId>>(emptySet())
    private val observerMapper = AppServerRuntimeEventMapper()

    override suspend fun sendConversationMessage(
        conversationId: ConversationId,
        request: MessageCreateRequest,
    ): Flow<LettaMessage> = send(conversationId, request)

    override suspend fun streamConversation(conversationId: ConversationId): Flow<TimelineStreamFrame> =
        stream(conversationId)

    override suspend fun listConversationMessages(
        conversationId: ConversationId,
        limit: Int?,
        after: String?,
        order: String?,
    ): List<LettaMessage> = list(conversationId, AppServerMessagePage(limit = limit, after = after, order = order))

    /** The App Server lists by conversation; an agent-wide read is the conversation's when one is named. */
    /**
     * ConversationAdminHandlers.kt:568 forwards the raw message ID and order. App Server
     * 0.34.98 letta.js:550964 passes both to the backend; letta.js:244166 excludes the
     * cursor and newer messages before reversing for desc (newest first). Page again with
     * the last returned ID, not its timestamp or a locally projected timeline identity.
     */
    override suspend fun listConversationMessagesBefore(
        conversationId: ConversationId,
        limit: Int,
        before: String,
        order: String,
    ): List<LettaMessage> = list(conversationId, AppServerMessagePage(limit = limit, before = before, order = order))

    /** The messages of [conversationId]; the App Server lists by conversation, so without one the answer is empty. */
    override suspend fun listAgentMessages(
        agentId: AgentId,
        limit: Int?,
        order: String?,
        conversationId: ConversationId?,
    ): List<LettaMessage> =
        conversationId?.value?.let { list(ConversationId(it), AppServerMessagePage(limit = limit, order = order)) }.orEmpty()

    /** Runs [request] as a turn on [conversation] and emits the turn's messages as they stream. */
    suspend fun send(conversation: ConversationId, request: MessageCreateRequest): Flow<LettaMessage> =
        sendAs(conversation, connection.agentIdFor(conversation), request)

    /** A selected chat knows its owner. Do not issue a local-only conversation_retrieve over Iroh. */
    internal fun sendAs(conversation: ConversationId, agent: AgentId, request: MessageCreateRequest): Flow<LettaMessage> {
        val ids = sendIds(conversation, agent)
        val command = turnCommand(ids, userInput(OutboundMessageCreate.decode(request)))
        return flow {
            markSending(conversation)
            try {
                val turn = AppServerSendTurn(ids)
                connection.turnEngine.runTurn(command).collect { draft ->
                    turn.messagesFor(draft).forEach { emit(it) }
                    turn.failureReason?.let { reason ->
                        throw TimelineTransportHttpException(502, "App Server turn failed: $reason")
                    }
                }
            } finally {
                markSettled(conversation)
            }
        }
    }

    /** [conversation]'s turns this client did not start, with heartbeats while the agent is idle. */
    suspend fun stream(conversation: ConversationId): Flow<TimelineStreamFrame> {
        val agent = runCatching { connection.agentIdFor(conversation) }.getOrDefault(AgentId(""))
        return merge(observedFrames(conversation, agent), heartbeats(connection.heartbeatInterval))
    }

    /** One `message.list` page of [conversation]. */
    suspend fun list(conversation: ConversationId, page: AppServerMessagePage): List<LettaMessage> =
        decodeAppServerMessageList(readPage(conversation, page))

    /** One history page for the ledger, asked again in smaller pages when the answer is too large. */
    override suspend fun listConversationMessagePage(
        request: TimelineRemotePageRequest,
        progress: TimelinePageProgress?,
    ): TimelineRemotePageResult = request.retrySmallerPages { readWindow(it, progress) }

    private suspend fun readWindow(request: TimelineRemotePageRequest, progress: TimelinePageProgress?): TimelineRemotePageResult {
        val cursor = request.continuation
        val limit = request.budget.maxMetadataRows
        val query = AppServerMessagePage(
            limit, (cursor as? TimelineContinuation.After)?.messageId?.value,
            (cursor as? TimelineContinuation.Before)?.messageId?.value,
            if (request.order == TimelineRemoteOrder.NewestFirst) "desc" else "asc",
        )
        val raw = readPage(ConversationId(request.scope.conversationId), query)
        val messages = decodeAppServerMessageList(raw)
        val envelope = raw as? JsonObject
        val next = envelope?.nextCursor()
        val more = (envelope?.get("has_more") as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
            ?: (next != null || messages.size >= limit)
        // A batched input has one timestamp for multiple prompts. The server's order is authoritative.
        val chronological = if (query.order == "desc") messages.asReversed() else messages
        val page = TimelineRemotePageAdapter.fromOrderedMessages(request, chronological, more, next.takeIf { more })
        return progress?.let { TimelineRemotePageProgressClassifier.classify(request, page, it) } ?: page
    }

    /** One picture in full, from the message the host named with its preview; null when it does not answer with that picture. */
    override suspend fun originalImage(conversation: String, ref: OriginalImage): UiMediaAttachment? {
        val part = connection.admin.call(MESSAGE_GET, buildJsonObject {
            put("conversation_id", conversation)
            put("message_id", ref.messageId)
            put("part_index", ref.partIndex.toString())
        })
        return (part as? JsonObject)?.let { originalAttachment(it, ref) }
    }

    private suspend fun readPage(conversation: ConversationId, page: AppServerMessagePage): JsonElement? {
        val result = try {
            connection.admin.call(MESSAGE_LIST, page.params(conversation))
        } catch (failure: IllegalStateException) {
            throw TimelineTransportHttpException(502, failure.message ?: "${MESSAGE_LIST.value} failed", failure)
        }
        return result
    }

    internal val replayed = MutableStateFlow<Map<String, List<AppServerQueueItem>>>(emptyMap())

    private fun observeSnapshot(received: AppServerReceivedFrame) {
        val update = received.frame as? AppServerInboundFrame.UpdateQueue ?: return
        val conversation = update.runtime.conversationId
        replayed.update { current ->
            val previous = current[conversation].orEmpty()
            val rows = if (received.raw["viewer_snapshot"] == JsonPrimitive(true)) update.items
            else update.items.filter { item -> previous.any { it.id == item.id } }
            if (rows.isEmpty()) current - conversation else current + (conversation to rows)
        }
        queueEngine?.observeQueueFrame(update)
    }

    /** Independent of the legacy observer: an overlapping local send never hides a foreign terminal. */
    internal fun turnSignals(conversation: ConversationId): Flow<TimelineTurnSignal<LettaMessage>> = flow {
        val running = TurnSignals()
        var generation: Long? = null
        connection.events.collect { received ->
            observeSnapshot(received)
            val next = received.connectionGeneration ?: generation
            if (generation != null && next != generation) {
                running.clear()
                emit(TimelineTurnSignal.Reconnected)
            }
            generation = next
            signalsFor(conversation, received, running).forEach { emit(it) }
        }
    }

    private fun signalsFor(
        conversation: ConversationId,
        received: AppServerReceivedFrame,
        running: TurnSignals,
    ): List<TimelineTurnSignal<LettaMessage>> {
        val frame = received.frame
        if (frame.runtime?.conversationId != conversation.value) return emptyList()
        return when (frame) {
            is AppServerInboundFrame.TurnFinished -> finished(frame, running)
            is AppServerInboundFrame.StreamDelta -> deltaSignals(frame, received, conversation, running)
            else -> emptyList()
        }
    }

    private fun finished(
        frame: AppServerInboundFrame.TurnFinished,
        running: TurnSignals,
    ): List<TimelineTurnSignal<LettaMessage>> {
        val key = running.finish(frame.runId, frame.turnId?.value) ?: return emptyList()
        val clean = frame.error == null && AppServerStopReason.boundaryOf(frame.stopReason) == AppServerTurnBoundary.Completed
        return listOf(TimelineTurnSignal.Finished(key, clean))
    }

    private fun deltaSignals(
        frame: AppServerInboundFrame.StreamDelta,
        received: AppServerReceivedFrame,
        conversation: ConversationId,
        running: TurnSignals,
    ): List<TimelineTurnSignal<LettaMessage>> {
        if (frame.subagentId != null) return emptyList()
        val first = running.idle
        val key = running.delta(received.turnKey(frame)) ?: return emptyList()
        val ids = observerIds(conversation, AgentId(frame.runtime.agentId)).copy(turnId = key, fallbackRunId = key)
        val command = turnCommand(ids, TurnInput.UserMessage(localMessageId = key, text = ""))
        return buildList {
            if (first) add(TimelineTurnSignal.Started(key))
            observerMapper.map(command, received).flatMap { it.toLettaMessages(ids) }.forEach {
                add(TimelineTurnSignal.Delta(it, key))
            }
        }
    }

    private fun observedFrames(conversation: ConversationId, agent: AgentId): Flow<TimelineStreamFrame> = flow {
        connection.events.collect { received ->
            observedMessages(received, conversation, agent).forEach { emit(TimelineStreamFrame.Message(it)) }
        }
    }

    private fun heartbeats(interval: Duration): Flow<TimelineStreamFrame> = flow {
        while (true) {
            delay(interval)
            if (!connection.isConnected.first()) break
            emit(TimelineStreamFrame.Heartbeat)
        }
    }

    private fun observedMessages(
        received: AppServerReceivedFrame,
        conversation: ConversationId,
        fallbackAgent: AgentId,
    ): List<LettaMessage> {
        val delta = observableDelta(received, conversation) ?: return emptyList()
        val agent = delta.runtime.agentId.takeIf { it.isNotBlank() }?.let(::AgentId) ?: fallbackAgent
        val ids = observerIds(conversation, agent)
        val observer = turnCommand(ids, TurnInput.UserMessage(localMessageId = "app-server-observer-${conversation.value}", text = ""))
        return observerMapper.map(observer, received).flatMap { draft -> draft.toLettaMessages(ids) }
    }

    /** [received] as a stream delta of [conversation] that no send of this client is already carrying. */
    private fun observableDelta(
        received: AppServerReceivedFrame,
        conversation: ConversationId,
    ): AppServerInboundFrame.StreamDelta? {
        val delta = received.frame as? AppServerInboundFrame.StreamDelta ?: return null
        if (delta.runtime.conversationId != conversation.value || delta.subagentId != null) return null
        return delta.takeUnless { isSending(conversation) }
    }

    private fun markSending(conversation: ConversationId) = activeSends.update { it + conversation }

    private fun markSettled(conversation: ConversationId) = activeSends.update { it - conversation }

    private fun isSending(conversation: ConversationId): Boolean = conversation in activeSends.value

    private fun turnCommand(ids: AppServerTurnIds, input: TurnInput): TurnCommand = TurnCommand(
        backendId = connection.backendId,
        runtimeId = RuntimeId("${connection.backendId.value}:${ids.conversation.value}"),
        agentId = ids.agent,
        conversationId = RuntimeConversationId(ids.conversation.value),
        input = input,
    )
}

/** A send's ids: fresh turn and fallback run ids, so each send is its own run. */
private fun sendIds(conversation: ConversationId, agent: AgentId) = AppServerTurnIds(
    agent = agent,
    conversation = conversation,
    turnId = "app-server-turn-${Uuid.random()}",
    fallbackRunId = "app-server-run-${Uuid.random()}",
)

/** The passive stream's ids: stable per conversation, so its rows keep their keys across frames. */
private fun observerIds(conversation: ConversationId, agent: AgentId) = AppServerTurnIds(
    agent = agent,
    conversation = conversation,
    turnId = "app-server-stream-turn-${conversation.value}",
    fallbackRunId = "app-server-stream-run-${conversation.value}",
)

private fun userInput(outbound: OutboundMessageCreate): TurnInput = TurnInput.UserMessage(
    localMessageId = outbound.otid ?: "app-server-local-${Uuid.random()}",
    text = outbound.text,
    contentPartsJson = outbound.contentParts?.toString(),
)

/** The ids a turn's runtime events are mapped under. */
internal data class AppServerTurnIds(
    val agent: AgentId,
    val conversation: ConversationId,
    val turnId: String,
    /** Used when a draft carries no run id of its own. */
    val fallbackRunId: String,
)

/**
 * One send's runtime events as timeline messages. A failed terminal becomes an error row (unless
 * the reply already landed) and sets [failureReason], which fails the send so the loop marks the
 * prompt failed.
 */
internal class AppServerSendTurn(private val ids: AppServerTurnIds) {
    private var deliveredAssistantContent = false
    private var mainReplyCompleted = false

    /** Set once the turn failed with a notice worth showing; the caller fails the send on it. */
    var failureReason: String? = null
        private set

    fun messagesFor(draft: RuntimeEventDraft): List<LettaMessage> {
        val lifecycle = draft.payload as? RuntimeEventPayload.RunLifecycleChanged
        if (lifecycle?.status == RuntimeRunStatus.Failed) return failure(draft, lifecycle)
        if (completesMainReply(draft.payload)) mainReplyCompleted = true
        return draft.toLettaMessages(ids).onEach { message ->
            if (message is AssistantMessage && message.content.isNotBlank()) deliveredAssistantContent = true
        }
    }

    private fun failure(draft: RuntimeEventDraft, lifecycle: RuntimeEventPayload.RunLifecycleChanged): List<LettaMessage> {
        val notice = TurnFailureNotices.forFailedTerminal(
            reason = lifecycle.reason,
            deliveredAssistantContent = deliveredAssistantContent,
            mainReplyCompleted = mainReplyCompleted,
        ) ?: return emptyList()
        failureReason = lifecycle.reason ?: "unknown"
        val runId = draft.runId?.value ?: ids.fallbackRunId
        return listOf(
            ErrorMessage(
                id = turnFailureNoticeId(runId),
                contentRaw = JsonPrimitive(notice.message),
                code = notice.kind,
                runId = runId,
            ),
        )
    }

    private fun completesMainReply(payload: RuntimeEventPayload): Boolean = when (payload) {
        is RuntimeEventPayload.RemoteStreamFrame -> payload.messageType == "stop_reason" &&
            TurnFailureNotices.isCompletedMainReplyStopReason(TurnFailureNotices.stopReasonFromStreamDeltaBody(payload.body))
        is RuntimeEventPayload.RunLifecycleChanged -> payload.status == RuntimeRunStatus.Completed
        else -> false
    }
}

private fun RuntimeEventDraft.toLettaMessages(ids: AppServerTurnIds): List<LettaMessage> =
    RuntimeEventServerFrameMapper.map(
        payload = payload,
        context = RuntimeEventServerFrameMapper.Context(
            agentId = agentId?.value?.takeIf { it.isNotBlank() } ?: ids.agent.value,
            conversationId = conversationId?.value?.takeIf { it.isNotBlank() } ?: ids.conversation.value,
            turnId = ids.turnId,
            runId = runId?.value?.takeIf { it.isNotBlank() } ?: ids.fallbackRunId,
        ),
    ).mapNotNull(WsFrameMapper::toLettaMessage)

/** The cursors one `message.list` accepts. */
data class AppServerMessagePage(
    val limit: Int? = null,
    val after: String? = null,
    val before: String? = null,
    val order: String? = null,
) {
    fun params(conversation: ConversationId): JsonObject = buildJsonObject {
        put("conversation_id", conversation.value)
        limit?.let { put("limit", it.toString()) }
        after?.let { put("after", it) }
        before?.let { put("before", it) }
        order?.let { put("order", it) }
    }
}

private val MESSAGE_LIST = AppServerAdminMethod("message.list")
private val MESSAGE_GET = AppServerAdminMethod("message.get")

private const val APP_SERVER_TIMELINE_BACKEND_ID: String = "app-server"

/** Idle-stream heartbeat, matching the Iroh admin gateway's, so the loop's silence timeout never fires on a quiet agent. */
private const val APP_SERVER_STREAM_HEARTBEAT_MS: Long = 15_000L

private fun AppServerReceivedFrame.turnKey(frame: AppServerInboundFrame.StreamDelta): String? {
    val payload = frame.delta as? JsonObject
    return listOf("run_id", "turn_id").firstNotNullOfOrNull { name ->
        ((payload?.get(name) ?: raw[name]) as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    }
}

private fun JsonObject.nextCursor(): TimelineContinuation? {
    fun cursor(field: String) = (get(field) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }
        ?.let { TimelineMessageId(it.content) }
    return cursor("next_before")?.let { TimelineContinuation.Before(it) }
        ?: cursor("next_after")?.let { TimelineContinuation.After(it) }
}
