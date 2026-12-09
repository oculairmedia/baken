package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal sealed interface LiveContextResult {
    data class Ready(val context: LiveContext) : LiveContextResult
    data class Unavailable(val reason: String) : LiveContextResult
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
            if (context.canRelease()) LiveContextResult.Ready(context) else LiveContextResult.Unavailable("expired_or_revoked")
        }
        if (result == null) prepared.cancel()
        return result ?: LiveContextResult.Unavailable("preparation_timeout")
    }
}

internal class LiveContext(
    private val request: LiveContextRequest,
    private val revision: String,
    private val evidence: String,
    private val mayRelease: () -> Boolean,
) {
    val binding = "${request.call.value}:${request.agent.value}:${request.conversation.value}:$revision"

    fun canRelease(): Boolean = mayRelease()
    fun frame() = buildJsonObject {
        put("type", "baken.live_context.v1")
        put("call", request.call.value)
        put("agent", request.agent.value)
        put("conversation", request.conversation.value)
        put("revision", revision)
        put("evidence", evidence)
    }.toString()

    fun observe(stage: String) = Telemetry.event(
        "VoiceLiveRoutes", "live.context.$stage", "callId" attr request.call.value, "revision" attr revision,
        "digest" attr digest(evidence),
    )
}

private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
    .joinToString("") { "%02x".format(it) }

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal class LiveContextRequest(val call: VoiceCallId, val agent: AgentId, val conversation: ConversationId) {
    fun mayRead(context: AdminRpcRequestContext): Boolean =
        context.canAccessConversation(conversation.value) &&
            context.authorizedAgentIds?.contains(agent.value) != false &&
            IrohPeerCapabilities.isAllowed(context.grantedCapabilities, IrohPeerCapabilities.CHAT_READ)

    fun hasWireIds(): Boolean = listOf(call.value, agent.value, conversation.value).all(idPattern::matches)
}

private val idPattern = Regex("[A-Za-z0-9_-]{1,128}")

internal fun interface LiveTranscriptReader {
    suspend fun read(mayRead: () -> Boolean): JsonArray?
}

internal fun interface LiveEvidenceSelection {
    suspend fun select(spans: List<TranscriptSpan>, mayRead: () -> Boolean): String?
}

/** Prepares an excerpt while its connection still owns the selected conversation. */
internal class LiveContextPreparation(
    private val request: LiveContextRequest,
    private val isAuthorized: () -> Boolean,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    suspend fun prepare(
        selection: LiveEvidenceSelection = LiveEvidenceSelection { spans, _ -> keywordEvidence(spans) },
        rows: LiveTranscriptReader,
    ): LiveContext? {
        if (!request.hasWireIds() || !isAuthorized()) return null
        val started = clock.markNow()
        val mayRead = { isAuthorized() && started.elapsedNow().inWholeMilliseconds < 1_000 }
        return try {
            withTimeoutOrNull(900) { readHandoff(rows, selection, mayRead) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun readHandoff(
        rows: LiveTranscriptReader,
        selection: LiveEvidenceSelection,
        mayRead: () -> Boolean,
    ): LiveContext? {
        val snapshot = readSnapshot(rows, mayRead) ?: return null
        val spans = parseTranscript(snapshot) ?: return null
        val evidence = selection.select(spans, mayRead)?.takeIf { it.isNotBlank() && fitsLiveEvidence(it) }
            ?: keywordEvidence(spans) ?: return null
        return if (sameSnapshot(rows, snapshot, mayRead)) {
            LiveContext(request, digest(snapshot.toString()), evidence, mayRead)
        } else {
            null
        }
    }

    private suspend fun readSnapshot(rows: LiveTranscriptReader, mayRead: () -> Boolean): JsonArray? =
        rows.read(mayRead)?.takeIf { it.size in 1..8 }?.takeIf { mayRead() }

    private suspend fun sameSnapshot(rows: LiveTranscriptReader, snapshot: JsonArray, mayRead: () -> Boolean): Boolean {
        if (!mayRead()) return false
        return rows.read(mayRead) == snapshot && mayRead()
    }
}

internal fun keywordEvidence(spans: List<TranscriptSpan>): String? {
    val complete = spans.joinToString("\n", transform = TranscriptSpan::render)
    if (complete.isEmpty()) return null
    if (fitsLiveEvidence(complete)) return complete
    val selected = mutableListOf<String>()
    for (span in spans.asReversed()) {
        val remaining = 1024 - selected.sumOf { it.encodeToByteArray().size } - selected.size
        val rendered = boundedSpan(span, remaining) ?: break
        selected.add(rendered)
    }
    return selected.takeIf { it.isNotEmpty() }?.asReversed()?.joinToString("\n")
}

private fun boundedSpan(span: TranscriptSpan, budget: Int): String? {
    if (budget <= 0) return null
    val full = span.render()
    if (full.encodeToByteArray().size <= budget) return full
    // Search by code point, not UTF-16 unit, so truncation never splits a surrogate pair.
    val points = span.text.codePoints().toArray()
    var low = 1
    var high = points.size
    var best: String? = null
    while (low <= high) {
        val count = (low + high) / 2
        val start = (count + 1) / 2
        val end = count / 2
        val text = String(points, 0, start) + "..." + String(points, points.size - end, end)
        val candidate = span.copy(text = text).render()
        if (candidate.encodeToByteArray().size <= budget) {
            best = candidate
            low = count + 1
        } else {
            high = count - 1
        }
    }
    return best
}

internal fun fitsLiveEvidence(text: String): Boolean = text.encodeToByteArray().size <= 1024

internal enum class TranscriptRole(val wireName: String) {
    User("user"),
    Assistant("assistant"),
}

internal data class TranscriptSpan(val role: TranscriptRole, val message: MessageId, val text: String) {
    fun render(): String = "${role.wireName} [${message.value}]: ${JsonPrimitive(text)}"
}

/** Unsupported rows are ignored. A malformed user or assistant row invalidates the handoff. */
private fun parseTranscript(snapshot: JsonArray): List<TranscriptSpan>? = buildList {
    for (row in snapshot.asReversed().filterIsInstance<JsonObject>()) {
        val role = transcriptRole(row) ?: continue
        val message = row.string("id")?.takeIf(idPattern::matches) ?: return null
        transcriptText(row)?.takeIf { it.isNotBlank() }?.let { text ->
            add(TranscriptSpan(role, MessageId(message), text))
        }
    }
}

private fun transcriptRole(row: JsonObject): TranscriptRole? =
    when (row.string("message_type") ?: row.string("role")) {
        "user_message", "user" -> TranscriptRole.User
        "assistant_message", "assistant" -> TranscriptRole.Assistant
        else -> null
    }

private val automaticContext = Regex("(?is)<(system-reminder|environment_context)>.*?(?:</\\1>|\\z)")

private fun transcriptText(row: JsonObject): String? {
    val text = row.string("content") ?: (row["content"] as? JsonArray)
        ?.mapNotNull(::textPart)?.joinToString("\n") ?: return null
    return automaticContext.replace(text, "").trim()
}

private fun textPart(part: JsonElement): String? =
    (part as? JsonObject)?.takeIf { it.string("type") == "text" }?.string("text")
