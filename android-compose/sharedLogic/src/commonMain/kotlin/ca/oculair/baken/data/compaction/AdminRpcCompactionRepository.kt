package ca.oculair.baken.data.compaction

import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeLinkClosure
import ca.oculair.baken.data.transport.iroh.AdminRpcErrors
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Compaction through the Iroh host's `conversation.compact` admin_rpc.
 *
 * A host that predates the relay answers "Unknown method" and one without a native App Server
 * client `capability_unavailable`: both are [CompactionOutcome.Unsupported], so the button hides
 * rather than failing (the Tool Detail pattern). A transport with no admin_rpc at all (a
 * direct App Server session) is unsupported the same way.
 */
internal class AdminRpcCompactionRepository(
    private val rpc: AdminRpcInvoker,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : CompactionRepository {
    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    override suspend fun compact(request: CompactionRequest): CompactionOutcome {
        val params = buildJsonObject {
            put(OPERATION, Uuid.random().toString())
            put(ConversationCompactRpc.AGENT_ID, request.agentId.value)
            put(ConversationCompactRpc.CONVERSATION_ID, request.wireConversationId)
            request.mode?.let { put(ConversationCompactRpc.MODE, it.wire) }
        }
        return call(params).getOrElse { error ->
            if (lost(error)) recover(params) else classify(error.message.orEmpty())
        }
    }

    private suspend fun call(params: JsonObject) = runCatchingCancellable {
        rpc.invoke(ConversationCompactRpc.METHOD, params)
    }.map { result -> result?.let(::decode) ?: CompactionOutcome.Failed("") }

    // Never include agent_id: legacy hosts require it, so a probe cannot execute there.
    private suspend fun recover(params: JsonObject): CompactionOutcome {
        currentCoroutineContext()[CheckingCompact]?.notifyLost?.invoke()
        val probe = buildJsonObject {
            put(CHECK, params.getValue("agent_id"))
            put(OPERATION, params.getValue(OPERATION))
            put("conversation_id", params.getValue("conversation_id"))
        }
        for (pause in RECONNECT_DELAYS) {
            delay(pause.seconds)
            val answer = runCatchingCancellable { rpc.invoke(ConversationCompactRpc.METHOD, probe) }
            val failure = answer.exceptionOrNull()
            if (failure != null && lost(failure)) continue
            return recovered(answer, params)
        }
        return CompactionOutcome.Failed("")
    }

    private suspend fun recovered(answer: Result<JsonElement?>, params: JsonObject): CompactionOutcome {
        val result = answer.getOrElse { failure ->
            val message = failure.message.orEmpty()
            return if (message.contains("agent_id required") || message.contains("missing agent_id")) {
                CompactionOutcome.Failed("")
            } else classify(message)
        }
        return when (result) {
            null -> CompactionOutcome.Failed("")
            notReceived -> call(params).getOrElse { classify(it.message.orEmpty()) }
            else -> decode(result)
        }
    }

    private fun lost(error: Throwable): Boolean {
        val carrier = (error as? NodeCarrierException)?.failure
        if (carrier != null) return carrier == NodeCarrierFailure.Closed(NodeLinkClosure.LOST)
        // Some transports have already flattened the exception into the RPC error field.
        val message = error.message.orEmpty()
        return message == NodeCarrierFailure.Closed(NodeLinkClosure.LOST).toString() ||
            message.startsWith("Not connected", ignoreCase = true)
    }

    private fun decode(result: JsonElement): CompactionOutcome = try {
        json.decodeFromJsonElement(ConversationCompactResult.serializer(), result).toOutcome()
    } catch (@Suppress("SwallowedException") unreadable: IllegalArgumentException) {
        CompactionOutcome.Failed("The host returned an unreadable compaction result")
    }

    private fun classify(message: String): CompactionOutcome = when {
        AdminRpcErrors.isUnknownMethod(message) -> CompactionOutcome.Unsupported
        message.contains(CAPABILITY_UNAVAILABLE) || message.contains(NO_ADMIN_RPC) -> CompactionOutcome.Unsupported
        message.startsWith(PENDING) -> CompactionOutcome.Pending
        else -> CompactionOutcome.Failed(message.removePrefix(FAILED_PREFIX).compactReason())
    }

    private companion object {
        const val CAPABILITY_UNAVAILABLE = "capability_unavailable"
        const val NO_ADMIN_RPC = "admin_rpc is not supported"
        val RECONNECT_DELAYS = listOf(1, 2, 4, 8, 15)
        const val PENDING = "compaction_pending"
        const val FAILED_PREFIX = "compaction_failed: "
    }
}
