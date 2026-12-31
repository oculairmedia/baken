package ca.oculair.baken.runtime.local

import java.io.OutputStream
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@JvmInline
internal value class ResponseModelId(val value: String)

/** OpenAI `finish_reason` values the bridge sends. */
internal enum class FinishReason(val wire: String) {
    Stop("stop"),
    /** The reply reached the output limit the client asked for. */
    Length("length"),
    ToolCalls("tool_calls"),
}

/** One completion; only streaming requests attach the token observer. */
internal class OpenAiCompletions(
    private val json: Json,
    val output: OutputStream,
    private val model: ResponseModelId,
    val generation: OnDeviceGeneration,
) {
    private val id = "chatcmpl-${UUID.randomUUID()}"
    private val created = Instant.now().epochSecond
    fun completionBody(reply: OnDeviceReply, finishReason: FinishReason): JsonObject =
        completion(model, message = buildJsonObject {
            put("role", "assistant")
            if (reply.text.isEmpty() && reply.toolCalls.isNotEmpty()) put("content", null as String?) else put("content", reply.text)
            if (reply.toolCalls.isNotEmpty()) put("tool_calls", toolCallsJson(reply.toolCalls))
        }, finishReason = finishReason)
    private var sent = 0
    val started get() = sent > 0

    fun emit(text: String) {
        val end = safeEnd(text, generation.limits.stopSequences)
        if (end <= sent) return
        if (!started && text.isBlank()) return
        if (!started) output.writeSseHeaders()
        output.writeChunk(buildJsonObject {
            if (!started) put("role", "assistant")
            put("content", text.substring(sent, end))
        }, finishReason = null)
        output.flush()
        sent = end
    }

    fun fail(error: JsonObject) {
        output.write("data: $error\n\n".toByteArray(Charsets.UTF_8))
        output.writeDone()
    }

    fun finish(reply: OnDeviceReply, finishReason: FinishReason) {
        if (!started) output.writeSseHeaders()
        val emptyAnswer = !started && reply.toolCalls.isEmpty()
        if (reply.text.length > sent || emptyAnswer) {
            output.writeChunk(buildJsonObject {
                if (!started) put("role", "assistant")
                put("content", reply.text.drop(sent))
            }, finishReason = null)
        }
        if (reply.toolCalls.isNotEmpty()) {
            output.writeChunk(buildJsonObject {
                put("role", "assistant")
                put("tool_calls", toolCallsJson(reply.toolCalls))
            }, finishReason = null)
        }
        output.writeChunk(buildJsonObject {}, finishReason)
        output.writeDone()
    }

    private fun completion(model: ResponseModelId, message: JsonObject, finishReason: FinishReason): JsonObject =
        buildJsonObject {
            put("id", "chatcmpl-${UUID.randomUUID()}")
            put("object", "chat.completion")
            put("created", Instant.now().epochSecond)
            put("model", model.value)
            put(
                "choices",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("index", 0)
                            put("message", message)
                            put("finish_reason", finishReason.wire)
                        },
                    )
                },
            )
        }

    private fun toolCallsJson(calls: List<OnDeviceToolCall>): JsonArray = buildJsonArray {
        calls.forEachIndexed { index, call ->
            add(
                buildJsonObject {
                    put("index", index)
                    put("id", call.id ?: "call_${UUID.randomUUID()}")
                    put("type", "function")
                    put(
                        "function",
                        buildJsonObject {
                            put("name", call.name)
                            put("arguments", call.argumentsJson)
                        },
                    )
                },
            )
        }
    }

    /** A chunk's `finish_reason` is null until the last one, which carries an empty delta. */
    private fun OutputStream.writeChunk(delta: JsonObject, finishReason: FinishReason?) {
        val body = buildJsonObject {
            put("id", id)
            put("object", "chat.completion.chunk")
            put("created", created)
            put("model", model.value)
            put(
                "choices",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("index", 0)
                            put("delta", delta)
                            put("finish_reason", finishReason?.wire)
                        },
                    )
                },
            )
        }
        write("data: ${json.encodeToString(JsonObject.serializer(), body)}\n\n".toByteArray(Charsets.UTF_8))
    }

    private fun OutputStream.writeSseHeaders() {
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nConnection: close\r\n\r\n"
        write(headers.toByteArray(Charsets.UTF_8))
    }

    private fun OutputStream.writeDone() {
        write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
        flush()
    }
}

internal const val NON_RETRYABLE_STATUS = 422

internal fun finishReasonOf(reply: OnDeviceReply, generation: OnDeviceGeneration): FinishReason = when {
    reply.toolCalls.isNotEmpty() -> FinishReason.ToolCalls
    generation.stopReason == OnDeviceStopReason.MaxTokens && generation.limits.capIsRequested -> FinishReason.Length
    else -> FinishReason.Stop
}

/** Hold a partial stop marker until the next token disambiguates it. */
private fun safeEnd(text: String, stops: List<String>): Int {
    val held = stops.maxOfOrNull { marker ->
        (minOf(marker.length - 1, text.length) downTo 1).firstOrNull { size ->
            text.regionMatches(text.length - size, marker, 0, size)
        } ?: 0
    } ?: 0
    return text.length - held
}
