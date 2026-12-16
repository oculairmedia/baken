package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import java.security.MessageDigest
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One handshake opportunity; preparation finishing after it is deliberately discarded. */
internal class LiveContextSlot {
    private var closed = false
    private var prepared: LiveContext? = null

    @Synchronized fun publish(context: LiveContext) {
        if (!closed) prepared = context
    }

    @Synchronized fun take(): LiveContext? {
        closed = true
        return prepared.also { prepared = null }?.takeIf { it.fresh() }
    }
}

internal class LiveContext(
    private val call: String,
    private val agent: String,
    private val conversation: String,
    private val revision: String,
    private val evidence: String,
    private val started: kotlin.time.ComparableTimeMark,
) {
    val binding = "$call:$agent:$conversation:$revision"
    fun fresh() = started.elapsedNow().inWholeMilliseconds < 1_000
    fun frame() = buildJsonObject {
        put("type", "baken.live_context.v1")
        put("call", call)
        put("agent", agent)
        put("conversation", conversation)
        put("revision", revision)
        put("evidence", evidence)
    }.toString()

    fun observe(stage: String) = Telemetry.event(
        "VoiceLiveRoutes", "live.context.$stage", "callId" attr call, "revision" attr revision,
        "digest" attr digest(evidence),
    )
}

private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
    .joinToString("") { "%02x".format(it) }

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Trial keyword baseline: keep intact enumerations and adjacent plain-text turns, never infer approval. */
internal suspend fun prepareLiveContext(
    call: String,
    agent: String,
    conversation: String,
    rows: suspend () -> JsonArray?,
): LiveContext? {
    if (listOf(call, agent, conversation).any { !it.matches(Regex("[A-Za-z0-9_-]{1,128}")) }) return null
    val started = TimeSource.Monotonic.markNow()
    return try {
        withTimeoutOrNull(900) {
            val snapshot = rows()?.takeIf { it.size in 1..8 } ?: return@withTimeoutOrNull null
            val spans = snapshot.asReversed().mapNotNull { value ->
                val row = value as? JsonObject ?: return@mapNotNull null
                val role = when (row.string("message_type") ?: row.string("role")) {
                    "user_message", "user" -> "user"
                    "assistant_message", "assistant" -> "assistant"
                    else -> return@mapNotNull null
                }
                val id = row.string("id")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,128}")) } ?: return@withTimeoutOrNull null
                val parts = row["content"] as? JsonArray
                val text = row.string("content") ?: parts?.map { part ->
                    val obj = part as? JsonObject ?: return@withTimeoutOrNull null
                    if (obj.string("type") != "text") return@withTimeoutOrNull null
                    obj.string("text") ?: return@withTimeoutOrNull null
                }?.joinToString("\n") ?: return@withTimeoutOrNull null
                if (text.length > 1024) return@withTimeoutOrNull null
                Triple(role, id, text)
            }
            if (spans.none { (_, _, text) -> Regex("(?m)^1[.)] .+\\n2[.)] ").containsMatchIn(text) }) {
                return@withTimeoutOrNull null
            }
            val evidence = spans.joinToString("\n") { (role, id, text) -> "$role [$id]: ${JsonPrimitive(text)}" }
            if (evidence.encodeToByteArray().size > 1024 || rows() != snapshot) return@withTimeoutOrNull null
            LiveContext(call, agent, conversation, digest(snapshot.toString()), evidence, started)
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}
