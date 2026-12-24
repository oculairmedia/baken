package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.fanout.StreamIntegrityMonitor
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId as ModelConversationId
import ca.oculair.baken.runtime.ConversationId
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Dedupe for client message ids, shared by every connection of one [IrohNodeEndpoint] (the
 * server process binds one).
 *
 * Moving this off a per-[IrohNodeConnection] set means a redial that re-delivers
 * the SAME `client_message_id` on a fresh connection is still recognised as a
 * duplicate and never double-runs the turn. Bounded LRU (insertion-order
 * eviction) keeps memory flat; the trade-off is that a re-delivery older than
 * [maxIds] entries can slip through, which is acceptable for the reconnect
 * window this guards.
 *
 * A turn is identified the way the durable [TurnJournal] identifies it: by its owning agent,
 * its conversation and its client message id. The same id in another conversation is another
 * turn, so it runs.
 *
 * Thread-safe: several connections in one process may mark ids concurrently.
 */
class ProcessScopedClientMessageDedupe(
    private val maxIds: Int = DEFAULT_MAX_IDS,
    private val trimCount: Int = DEFAULT_TRIM_COUNT,
) {
    private val lock = Any()
    private val ids = LinkedHashSet<Triple<AgentId, ModelConversationId, String>>()

    /**
     * Returns true when turn [turn] (its client message id) of [conversation], owned by [agent],
     * is seen for the first time, false when it is a duplicate.
     */
    fun markHandled(agent: AgentId, conversation: ModelConversationId, turn: String): Boolean = synchronized(lock) {
        if (!ids.add(Triple(agent, conversation, turn))) return false
        if (ids.size > maxIds) {
            val iterator = ids.iterator()
            var removed = 0
            while (removed < trimCount && iterator.hasNext()) {
                iterator.next()
                iterator.remove()
                removed++
            }
        }
        true
    }

    /** Releases [turn] after a definite refusal, so a retry with the same client message id is admitted again. */
    internal fun forget(agent: AgentId, conversation: ModelConversationId, turn: String): Unit = synchronized(lock) {
        ids.remove(Triple(agent, conversation, turn))
    }

    /** Whether turn [turn] of [conversation], owned by [agent], is currently remembered as handled. */
    fun contains(agent: AgentId, conversation: ModelConversationId, turn: String): Boolean =
        synchronized(lock) { ids.contains(Triple(agent, conversation, turn)) }

    fun size(): Int = synchronized(lock) { ids.size }

    companion object {
        const val DEFAULT_MAX_IDS = 512
        const val DEFAULT_TRIM_COUNT = 128
    }
}

/**
 * Per-connection set of followed conversations.
 *
 * A single [IrohNodeConnection] owns ONE [ViewerHandle] identity (its selfViewer) and follows a bounded set of
 * conversations: every conversation it read successfully (`message.list`, `feed.subscribe`) or sent into
 * (`runtime_start`), up to [maxFollowed]. Reading another conversation adds it and never drops the others, so a client
 * with several open surfaces (desktop tabs, previews, docked and subagent views, each running its own read) keeps
 * receiving pushes for all of them. The only de-scope is eviction of the least recently read conversation once the set
 * is full, reported through [onEvicted]; disconnect releases them all ([ConnectionRegistry.release]).
 *
 * A request's conversation is followed while the request runs and stays followed only if the request succeeds: a failed
 * request never leaves a conversation followed that was not followed before it, even when several requests fail
 * concurrently.
 *
 * [currentConversation] is still ONE conversation: the newest one in good standing (the newest confirmed read, or a newer
 * request still running). It scopes what a peer bounded to the conversation it views may read
 * ([IrohPeerCapabilities.conversationScope]); following more conversations deliberately grants no wider read access.
 *
 * Signals arrive on different BiStreams (control channel vs admin_rpc streams), so every change runs under [mutex].
 * Registry mutations are best-effort: a failing register/unregister never propagates into the caller.
 */
internal class ConversationViewerSubscription(
    private val registry: ConnectionRegistry,
    private val registration: ViewerRegistration,
    private val maxFollowed: Int = DEFAULT_MAX_FOLLOWED_CONVERSATIONS,
    private val onEvicted: (conversation: ConversationId) -> Unit = {},
) {
    init {
        require(maxFollowed > 0) { "a connection must be able to follow at least one conversation" }
    }

    private val mutex = Mutex()
    private val viewer: ViewerHandle = registration.viewer

    private val feedLock = Any()
    private val openFeedReads = mutableMapOf<String, Int>()
    private val committedFeedReads = mutableSetOf<String>()

    val hasFeedReads: Boolean get() = synchronized(feedLock) {
        openFeedReads.isNotEmpty() || committedFeedReads.isNotEmpty()
    }

    fun readsFeed(conversation: String): Boolean = synchronized(feedLock) { conversation in committedFeedReads }

    /** Allow authorized pushes immediately, but preserve ordinary stream fanout until the page succeeds. */
    fun observeFeed(conversation: ConversationId, feed: Boolean): (Boolean) -> Unit {
        if (!feed) return {}
        val id = conversation.value
        synchronized(feedLock) { openFeedReads[id] = (openFeedReads[id] ?: 0) + 1 }
        return { succeeded -> settleFeed(id, succeeded) }
    }

    private fun settleFeed(id: String, succeeded: Boolean) = synchronized(feedLock) {
        val count = openFeedReads[id] ?: return@synchronized
        if (count == 1) openFeedReads.remove(id) else openFeedReads[id] = count - 1
        if (succeeded) committedFeedReads.add(id)
    }

    /** Conversations a completed request (or a direct [subscribe]) confirmed, least recently read first. */
    private val followed = LinkedHashSet<String>()

    /** The conversation [currentConversation] reports. */
    @Volatile private var viewed: String? = null

    /** Order of every subscription signal; a higher number is a newer signal. */
    private var signals: Long = 0

    /** The newest view a completed request confirmed (or a direct [subscribe] set), and its signal number. */
    private var confirmed: String? = null
    private var confirmedAt: Long = 0

    /** Observations whose request has not finished yet, by signal number. */
    private val inFlight = mutableMapOf<Long, String>()
    /** Conversations evicted past the bound while a read of them was in flight; their cleanup waits for that read. */
    private val deferredEvictions = mutableSetOf<String>()

    /** The newest conversation in good standing (test/telemetry, and the scope of a bounded peer). */
    val currentConversation: String? get() = viewed

    /** Snapshot of the followed conversations, least recently read first (test/telemetry); readable without the lock. */
    val followedConversations: List<String> get() = followedSnapshot

    @Volatile private var followedSnapshot: List<String> = emptyList()

    /**
     * Follow [conversationId] at once (runtime_start: the conversation the client sends into). Returns true when this made
     * the connection a new viewer of it.
     */
    suspend fun subscribe(conversationId: String): Boolean = mutex.withLock {
        signals += 1
        confirmed = conversationId
        confirmedAt = signals
        val joined = registerLocked(conversationId)
        if (joined != null) followLocked(conversationId)
        viewed = conversationId.takeIf { joined != null }
        joined == true
    }

    /**
     * Follow [conversationId] while its request runs, returning a settle callback the caller invokes once with whether the
     * request succeeded. Success keeps it followed (most recently read); failure drops it unless it was already followed
     * or another request for it is still running. [onJoined] runs only when this made the connection a new viewer of
     * [conversationId]; a repeat page of a followed conversation is not a registration, but it does heal a registration
     * the registry dropped.
     */
    // letta-mobile-wisqe.2 F2: rollback guard for concurrent admin_rpc streams.
    suspend fun observe(conversationId: ConversationId, onJoined: () -> Unit = {}): suspend (Boolean) -> Unit {
        val signal = mutex.withLock {
            signals += 1
            inFlight[signals] = conversationId.value
            val joined = registerLocked(conversationId.value)
            if (joined != null) viewed = conversationId.value
            if (joined == true) onJoined()
            signals
        }
        return { succeeded -> settle(signal, succeeded) }
    }

    private suspend fun settle(signal: Long, succeeded: Boolean) {
        mutex.withLock {
            val target = inFlight.remove(signal) ?: return
            if (succeeded) {
                deferredEvictions -= target
                followLocked(target)
                if (signal > confirmedAt) {
                    confirmed = target
                    confirmedAt = signal
                }
            } else if (target !in followed && target !in inFlight.values) {
                runCatching { registry.unregister(target, viewer) }
                if (deferredEvictions.remove(target)) {
                    synchronized(feedLock) { committedFeedReads.remove(target) }
                    runCatching { onEvicted(ConversationId(target)) }
                }
            }
            val newest = inFlight.filterKeys { it > confirmedAt }.maxByOrNull { it.key }?.value
            viewed = (newest ?: confirmed)?.takeIf { it in followed || it in inFlight.values }
        }
    }

    /** Stop following every conversation. */
    suspend fun unsubscribe() {
        mutex.withLock {
            signals += 1
            confirmed = null
            confirmedAt = signals
            val all = followed + inFlight.values
            synchronized(feedLock) { openFeedReads.clear(); committedFeedReads.clear() }
            inFlight.clear()
            deferredEvictions.clear()
            followed.clear()
            followedSnapshot = emptyList()
            viewed = null
            all.forEach { runCatching { registry.unregister(it, viewer) } }
        }
    }

    /**
     * (Re-)registers [target] while this connection still owns the endpoint claim. A stale generation is rejected
     * atomically, so late polling from an overlapped reconnect cannot reclaim or evict its successor. True for a new
     * viewer, false for a repeat, null when refused.
     */
    private suspend fun registerLocked(target: String): Boolean? = runCatching {
        registry.registerJoining(ca.oculair.baken.data.model.ConversationId(target), registration)
    }.getOrNull()

    /** Marks [target] the most recently read followed conversation, evicting the least recently read past the bound. */
    private suspend fun followLocked(target: String) {
        followed.remove(target)
        followed.add(target)
        while (followed.size > maxFollowed) {
            val eldest = followed.first()
            followed.remove(eldest)
            if (eldest in inFlight.values) {
                deferredEvictions += eldest
                continue
            }
            runCatching { registry.unregister(eldest, viewer) }
            synchronized(feedLock) { committedFeedReads.remove(eldest) }
            runCatching { onEvicted(ConversationId(eldest)) }
        }
        followedSnapshot = followed.toList()
    }
}

/**
 * Most conversations one connection follows by default. One desktop on the live host read among 20-25 conversations; 32
 * covers that working set with margin, and a followed conversation costs one registry entry until it is written to.
 */
internal const val DEFAULT_MAX_FOLLOWED_CONVERSATIONS = 32

/**
 * Advertised in every auth_response. [IrohViewerHandle] draws each frame's
 * [ConnectionEventSeq] value inside the connection's stream write lock, so wire order is seq order
 * and a client may read a jump as a lost frame.
 */
internal const val ORDERED_EVENT_SEQ_CAPABILITY: String = StreamIntegrityMonitor.EVENT_SEQ_ORDERED_CAPABILITY

/**
 * Per-connection, atomically-incrementing `event_seq` source with a
 * process-scoped disjoint base (P3, fixes the shared companion-var race).
 *
 * Each connection reserves its own [ConnectionEventSeq] whose values increase
 * strictly monotonically (the P1 stream invariant), and different connections
 * draw from disjoint ranges so their seqs never collide within one process.
 */
internal class ConnectionEventSeq(base: Long) {
    private val counter = atomic(base)

    /** Strictly-monotonic next value for this connection. */
    fun next(): Long = counter.getAndIncrement()
}

internal object IrohEventSeqAllocator {
    private val nextBase = atomic(1L)

    /** Range width reserved per connection before the next base is handed out. */
    const val STRIDE = 1_000_000L

    fun newConnectionSeq(): ConnectionEventSeq = ConnectionEventSeq(nextBase.getAndAdd(STRIDE))
}

/**
 * Tracks tool_call ids opened by a turn's stream frames and closed by their
 * matching tool_return frames, so on failure/abort the server can synthesize a
 * terminal `tool_return(status=error, "cancelled")` for anything still open
 * — no tool_call is left dangling without a return.
 */
internal class OpenToolCallTracker {
    private val open = LinkedHashSet<String>()

    /** Observe a raw stream frame, updating the open-tool_call set. */
    fun observe(rawFrame: String) {
        val delta = DanglingToolCallSynthesizer.deltaOf(rawFrame) ?: return
        when (DanglingToolCallSynthesizer.messageType(delta)) {
            "tool_call_message",
            "approval_request_message" -> open += DanglingToolCallSynthesizer.toolCallIds(delta)
            "tool_return_message" -> open -= DanglingToolCallSynthesizer.toolReturnCallIds(delta).toSet()
            else -> Unit
        }
    }

    fun openIds(): List<String> = open.toList()

    fun isEmpty(): Boolean = open.isEmpty()

    fun close(toolCallId: String) {
        open.remove(toolCallId)
    }
}

/**
 * Pure helpers for the dangling-tool_call fix. Extracted so the frame parsing
 * and synthetic-return construction are unit-testable without a live QUIC
 * connection.
 */
internal object DanglingToolCallSynthesizer {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** The inner `delta` object of a stream_delta frame, or the frame itself. */
    fun deltaOf(rawFrame: String): JsonObject? = runCatching {
        val obj = json.parseToJsonElement(rawFrame).jsonObject
        obj["delta"]?.jsonObject ?: obj
    }.getOrNull()

    /**
     * FAIL-SOFT wire read. `.jsonPrimitive` THROWS on a
     * JsonArray/JsonObject, and these helpers run over RAW frames on the
     * fanout path where `id`, `status` and `content` can legitimately arrive
     * non-scalar. A throw here does not degrade one field — it escapes the turn
     * collect loop and settles the whole parent turn as a stream error.
     */
    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    fun messageType(delta: JsonObject): String? = delta.str("message_type")

    /** tool_call ids opened by a tool_call/approval_request delta. */
    fun toolCallIds(delta: JsonObject): List<String> {
        val explicit = (delta["tool_calls"] as? JsonArray)?.mapNotNull { element ->
            (element as? JsonObject)?.toolCallId()
        }.orEmpty()
        if (explicit.isNotEmpty()) return explicit
        (delta["tool_call"] as? JsonObject)?.toolCallId()?.let { return listOf(it) }
        return listOfNotNull(delta.str("tool_call_id") ?: delta.str("id"))
    }

    /** tool_call ids closed by a tool_return delta. */
    fun toolReturnCallIds(delta: JsonObject): List<String> {
        val direct = delta.str("tool_call_id")
        val nested = (delta["tool_return"] as? JsonObject)?.str("tool_call_id")
        return listOfNotNull(direct ?: nested)
    }

    private fun JsonObject.toolCallId(): String? =
        str("tool_call_id")
            ?: str("id")
            ?: (this["function"] as? JsonObject)?.str("tool_call_id")

    /**
     * Delta for a synthetic terminal tool_return closing an open tool_call after
     * a turn failure/abort. Status is `error` with a `cancelled` body so the
     * client renders the call as ended, not perpetually pending.
     */
    fun cancelledToolReturnDelta(toolCallId: String): JsonObject = buildJsonObject {
        put("message_type", "tool_return_message")
        put("tool_call_id", toolCallId)
        put("status", "error")
        put("tool_return", "cancelled")
    }
}

/**
 * Mirror the shim's tagAsOptimistic / cm-stream tagging on the
 * Iroh serve path. The Iroh stream forwards the App Server delta with its raw
 * provider id (letta-msg-*), but message.list later returns the SAME reply with a
 * DIFFERENT id namespace (ui-msg-*, null run) that shares NO identity field with
 * the stream — so mobile cannot dedupe the streamed row against the disk-fetched
 * copy and renders it twice (Iroh dupes; HTTPS does not, because the WS/HTTP shim
 * paths already apply this tag). Rewrite an assistant/reasoning stream_delta's id
 * to a stable `cm-stream-<message_id-or-otid>` / `cm-reason-<message_id-or-otid>`.
 * `message_id` is preferred because it identifies one logical assistant message;
 * run/turn are deliberately never used because they can contain several messages.
 * tool_call/tool_return keep their stable ids; frames without an exact stable alias
 * are left unchanged; idempotent.
 */
internal fun tagStreamDeltaForOptimisticDedup(
    delta: JsonObject,
): JsonObject {
    val messageType = delta["message_type"]?.let { (it as? JsonPrimitive)?.contentOrNull }
        ?: return delta
    val prefix = when (messageType) {
        "assistant_message" -> "cm-stream-"
        "reasoning_message", "hidden_reasoning_message" -> "cm-reason-"
        else -> return delta
    }
    val currentId = delta["id"]?.let { (it as? JsonPrimitive)?.contentOrNull }
    if (currentId != null && (currentId.startsWith("cm-stream-") || currentId.startsWith("cm-reason-"))) {
        return delta
    }
    val stableAlias = delta["message_id"]?.let { (it as? JsonPrimitive)?.contentOrNull }?.takeIf { it.isNotBlank() }
        ?: delta["otid"]?.let { (it as? JsonPrimitive)?.contentOrNull }?.takeIf { it.isNotBlank() }
        ?: delta["client_message_id"]?.let { (it as? JsonPrimitive)?.contentOrNull }?.takeIf { it.isNotBlank() }
        ?: return delta
    return buildJsonObject {
        delta.forEach { (k, v) -> if (k != "id") put(k, v) }
        put("id", "$prefix$stableAlias")
    }
}

/** Frame-level wrapper: parse a raw wire frame; if stream_delta, tag its inner delta id. */
internal fun retagStreamDeltaFrameForOptimisticDedup(rawFrame: String): String = runCatching {
    val obj = Json.parseToJsonElement(rawFrame).jsonObject
    if ((obj["type"] as? JsonPrimitive)?.contentOrNull != "stream_delta") return@runCatching rawFrame
    val delta = obj["delta"] as? JsonObject ?: return@runCatching rawFrame
    val taggedDelta = tagStreamDeltaForOptimisticDedup(delta)
    if (taggedDelta === delta) return@runCatching rawFrame
    buildJsonObject {
        obj.forEach { (k, v) -> if (k != "delta") put(k, v) }
        put("delta", taggedDelta)
    }.toString()
}.getOrDefault(rawFrame)
