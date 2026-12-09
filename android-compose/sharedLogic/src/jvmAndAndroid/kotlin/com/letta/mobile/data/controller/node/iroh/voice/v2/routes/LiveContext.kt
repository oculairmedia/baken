package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.LIVE_CONTEXT_ROWS
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.LiveMeta
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.MessageId
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import java.security.MessageDigest
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal sealed interface LiveContextResult {
    data class Ready(val context: LiveContext) : LiveContextResult
    data class Unavailable(val reason: String) : LiveContextResult {
        /** A missing or late handoff never stops a call; a revoked authorization or a failed send does. */
        val degradable: Boolean get() = reason == "preparation_failed" || reason == "preparation_timeout"
    }
}

internal class LiveContextSlot {
    private val prepared = CompletableDeferred<LiveContext?>()
    private val claimed = java.util.concurrent.atomic.AtomicBoolean(false)

    fun publish(context: LiveContext?): Boolean = prepared.complete(context)
    fun cancel() { prepared.cancel() }
    suspend fun take(): LiveContextResult {
        check(claimed.compareAndSet(false, true))
        val result = withTimeoutOrNull(900) {
            val context = prepared.await() ?: return@withTimeoutOrNull LiveContextResult.Unavailable("preparation_failed")
            if (context.stillAuthorized()) LiveContextResult.Ready(context) else LiveContextResult.Unavailable("expired_or_revoked")
        }
        if (result == null) prepared.cancel()
        return result ?: LiveContextResult.Unavailable("preparation_timeout")
    }
}

/** What one frame says: who the voice is, what the chat was about, and the latest turns. */
internal data class LiveContent(val meta: LiveMeta, val handoff: LiveHandoff, val seedFollows: Boolean = false) {
    /** Over exactly the text the adapter will see, so the host and adapter logs can be matched without logging it. */
    fun digestInput(): String = listOfNotNull(meta.agentName, meta.persona, handoff.summary, handoff.evidence).joinToString("\n")
}

internal class LiveContext(
    private val request: LiveContextRequest,
    private val revision: String,
    private val content: LiveContent,
    private val mayRelease: () -> Boolean,
    private val authorized: () -> Boolean = mayRelease,
) {
    val binding = "${request.call.value}:${request.agent.value}:${request.conversation.value}:$revision"

    /** Whether the chat excerpt may still go out: authorized and no older than the freshness window. */
    fun canRelease(): Boolean = mayRelease()

    /** Whether the call may still be told who it is, which does not go stale with the chat. */
    fun stillAuthorized(): Boolean = authorized()
    val hasIdentity: Boolean get() = content.meta.hasIdentity

    /** [withChat] false leaves out the summary and excerpt, as for a snapshot that went stale before the call attached. */
    fun frame(withChat: Boolean = true) = buildJsonObject {
        put("type", "baken.live_context.v1")
        put("call", request.call.value)
        put("agent", request.agent.value)
        put("conversation", request.conversation.value)
        put("revision", revision)
        content.meta.agentName?.let { put("agent_name", it) }
        content.meta.persona?.let { put("persona", it) }
        if (withChat) content.handoff.summary?.let { put("summary", it) }
        if (withChat) content.handoff.evidence?.let { put("evidence", it) }
        if (content.seedFollows) put("seed_follows", true)
    }.toString()

    fun observe(stage: String) = Telemetry.event(
        "VoiceLiveRoutes", "live.context.$stage", "callId" attr request.call.value, "revision" attr revision,
        "digest" attr digest(content.digestInput()), "tokens" attr (content.handoff.tokens),
        "named" attr (content.meta.agentName != null), "summary" attr (content.handoff.summary != null),
    )
}

private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
    .joinToString("") { "%02x".format(it) }

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * What a call may read. [chat] is false when the peer may address the agent but not read the selected conversation:
 * the voice still learns who it is, and nothing else.
 */
internal class LiveContextRequest(
    val call: VoiceCallId,
    val agent: AgentId,
    val conversation: ConversationId,
    val chat: Boolean = true,
) {
    fun mayRead(context: AdminRpcRequestContext): Boolean =
        context.authenticated && context.authorizedAgentIds?.contains(agent.value) != false &&
            (!chat || (context.canAccessConversation(conversation.value) &&
                IrohPeerCapabilities.isAllowed(context.grantedCapabilities, IrohPeerCapabilities.CHAT_READ)))

    fun hasWireIds(): Boolean = listOf(call.value, agent.value, conversation.value).all(idPattern::matches)
}

private val idPattern = Regex("[A-Za-z0-9_-]{1,128}")

internal fun interface LiveTranscriptReader {
    suspend fun read(mayRead: () -> Boolean): JsonArray?
}

/** Indices of the turns a model judged essential and that therefore stay verbatim even when old; null: no judgment. */
internal fun interface LiveEvidenceSelection {
    suspend fun select(spans: List<TranscriptSpan>, mayRead: () -> Boolean): Set<Int>?
}

/** Prepares the handoff while its connection still owns the selected conversation. */
internal class LiveContextPreparation(
    private val request: LiveContextRequest,
    private val isAuthorized: () -> Boolean,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    suspend fun prepare(
        selection: LiveEvidenceSelection = LiveEvidenceSelection { _, _ -> null },
        meta: LiveMetaReader = LiveMetaReader.None,
        seedFollows: Boolean = false,
        rows: LiveTranscriptReader,
    ): LiveContext? {
        if (!request.hasWireIds() || !isAuthorized()) return null
        val started = clock.markNow()
        val mayRead = { isAuthorized() && started.elapsedNow().inWholeMilliseconds < 1_000 }
        return try {
            withTimeoutOrNull(900) { readHandoff(rows, selection, meta, seedFollows, mayRead) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun readHandoff(
        rows: LiveTranscriptReader,
        selection: LiveEvidenceSelection,
        metaReader: LiveMetaReader,
        seedFollows: Boolean,
        mayRead: () -> Boolean,
    ): LiveContext? = coroutineScope {
        val meta = async { runCatchingMeta(metaReader, mayRead) }
        val snapshot = if (request.chat) readSnapshot(rows, mayRead) else EMPTY
        val transcript = snapshot?.let(::parseTranscript)
        val identity = meta.await()
        if (!mayRead()) return@coroutineScope null
        // A chat that cannot be read, or changed while it was read, costs the excerpt and never the identity.
        val composed = transcript?.let {
            val pinned = if (it.spans.isEmpty()) null else selection.select(it.spans, mayRead)
            composeHandoff(it, identity.title.takeIf { request.chat }, pinned.orEmpty())
        }
        val settled = snapshot != null && (!request.chat || sameSnapshot(rows, snapshot, mayRead))
        val handoff = composed?.takeIf { settled } ?: LiveHandoff(null, null)
        if (!mayRead() || (handoff.isEmpty && !identity.hasIdentity)) return@coroutineScope null
        LiveContext(request, digest(snapshot?.toString().orEmpty()), LiveContent(identity, handoff, seedFollows), mayRead, isAuthorized)
    }

    private suspend fun runCatchingMeta(reader: LiveMetaReader, mayRead: () -> Boolean): LiveMeta = try {
        if (mayRead()) reader.read(mayRead) else LiveMeta()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        LiveMeta()
    }

    private suspend fun readSnapshot(rows: LiveTranscriptReader, mayRead: () -> Boolean): JsonArray? =
        rows.read(mayRead)?.takeIf { it.size <= LIVE_CONTEXT_ROWS }?.takeIf { mayRead() }

    private suspend fun sameSnapshot(rows: LiveTranscriptReader, snapshot: JsonArray, mayRead: () -> Boolean): Boolean {
        if (!mayRead()) return false
        return rows.read(mayRead) == snapshot && mayRead()
    }

    private companion object {
        val EMPTY = JsonArray(emptyList())
    }
}

internal enum class TranscriptPart { User, Assistant, Compaction, Other }

/** Unsupported rows are ignored. A malformed user or assistant row invalidates the handoff. */
internal fun parseTranscript(snapshot: JsonArray): LiveTranscript? {
    var compaction: String? = null
    val spans = mutableListOf<TranscriptSpan>()
    for (row in snapshot.asReversed().filterIsInstance<JsonObject>()) {
        when (transcriptPart(row)) {
            TranscriptPart.Compaction -> if (compaction == null) compaction = row.string("summary")?.takeIf { it.isNotBlank() }
            TranscriptPart.Other -> Unit
            else -> {
                val role = if (transcriptPart(row) == TranscriptPart.User) TranscriptRole.User else TranscriptRole.Assistant
                val message = row.string("id")?.takeIf(idPattern::matches) ?: return null
                transcriptText(row)?.takeIf { it.isNotBlank() }?.let { spans.add(TranscriptSpan(role, MessageId(message), it)) }
            }
        }
    }
    return LiveTranscript(spans, compaction)
}

private fun transcriptPart(row: JsonObject): TranscriptPart =
    when (row.string("message_type") ?: row.string("role")) {
        "user_message", "user" -> TranscriptPart.User
        "assistant_message", "assistant" -> TranscriptPart.Assistant
        "summary_message" -> TranscriptPart.Compaction
        else -> TranscriptPart.Other
    }

private val automaticContext = Regex("(?is)<(system-reminder|environment_context)>.*?(?:</\\1>|\\z)")

private fun transcriptText(row: JsonObject): String? {
    val text = row.string("content") ?: (row["content"] as? JsonArray)
        ?.mapNotNull(::textPart)?.joinToString("\n") ?: return null
    return automaticContext.replace(text, "").trim()
}

private fun textPart(part: JsonElement): String? =
    (part as? JsonObject)?.takeIf { it.string("type") == "text" }?.string("text")
