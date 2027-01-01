package ca.oculair.baken.data.compaction

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal const val OPERATION = "operation"
internal const val CHECK = "check_agent"
internal val notReceived = JsonPrimitive("compact_not_received")

/** Router lifetime. Disconnecting a waiter must not cancel a dispatched command. */
internal class CompactLedger {
    private val lock = Mutex()
    private val active = mutableMapOf<CompactionKey, CompletableDeferred<JsonElement>>()
    private val recent = linkedMapOf<Pair<CompactionKey, String>, CompletableDeferred<JsonElement>>()

    suspend fun answer(params: JsonObject, execute: suspend () -> JsonElement): JsonElement {
        val check = params.text(CHECK)
        val agent = check ?: requireNotNull(params.text("agent_id")) { "agent_id required" }
        val conversation = params.text("conversation_id").orEmpty().ifBlank { ConversationCompactRpc.DEFAULT_CONVERSATION }
        val key = CompactionKey(agent, conversation)
        val id = params.text(OPERATION)?.let { key to it }
        val mine = CompletableDeferred<JsonElement>()
        val result = lock.withLock {
            val existing = id?.let { recent[it] } ?: active[key]
            if (existing == null && check != null) return notReceived
            val shared = existing ?: mine.also { active[key] = it }
            if (id != null) recent[id] = shared
            shared
        }
        if (result === mine) finish(key, mine, execute)
        return result.await()
    }

    private suspend fun finish(key: CompactionKey, result: CompletableDeferred<JsonElement>, execute: suspend () -> JsonElement) {
        withContext(NonCancellable) {
            val answer = runCatching { execute() }
            lock.withLock {
                active.remove(key)
                answer.fold(result::complete, result::completeExceptionally)
                recent.filterValues { it.isCompleted }.keys.toList().dropLast(MAX_RESULTS).forEach { recent.remove(it) }
            }
        }
    }

    private fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull

    private companion object {
        const val MAX_RESULTS = 64
    }
}
