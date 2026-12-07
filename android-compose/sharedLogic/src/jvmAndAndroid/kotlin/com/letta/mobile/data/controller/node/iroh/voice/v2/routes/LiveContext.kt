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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
        val evidence = selection.select(spans, mayRead) ?: return null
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

private val numberedOptions = Regex("(?m)^1[.)] .+\n2[.)] ")

internal fun keywordEvidence(spans: List<TranscriptSpan>): String? =
    spans.takeIf { items -> items.any { numberedOptions.containsMatchIn(it.text) } }
        ?.joinToString("\n", transform = TranscriptSpan::render)?.takeIf(::fitsLiveEvidence)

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
        val text = transcriptText(row)?.takeIf { it.length <= 1024 } ?: return null
        add(TranscriptSpan(role, MessageId(message), text))
    }
}

private fun transcriptRole(row: JsonObject): TranscriptRole? =
    when (row.string("message_type") ?: row.string("role")) {
        "user_message", "user" -> TranscriptRole.User
        "assistant_message", "assistant" -> TranscriptRole.Assistant
        else -> null
    }

private fun transcriptText(row: JsonObject): String? {
    row.string("content")?.let { return it }
    val parts = row["content"] as? JsonArray ?: return null
    return parts.map { textPart(it) ?: return null }.joinToString("\n")
}

private fun textPart(part: JsonElement): String? =
    (part as? JsonObject)?.takeIf { it.string("type") == "text" }?.string("text")
