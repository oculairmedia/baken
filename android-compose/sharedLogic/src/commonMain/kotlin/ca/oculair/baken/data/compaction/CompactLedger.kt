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
    private class Flight(val mode: String?, val answer: CompletableDeferred<JsonElement>)
    private val active = mutableMapOf<CompactionKey, Flight>()
    private val recent = linkedMapOf<Pair<CompactionKey, String>, CompletableDeferred<JsonElement>>()

    suspend fun answer(params: JsonObject, execute: suspend () -> JsonElement): JsonElement {
        val check = params.text(CHECK)
        val agent = check ?: requireNotNull(params.text("agent_id")) { "agent_id required" }
        val conversation = params.text("conversation_id").orEmpty().ifBlank { ConversationCompactRpc.DEFAULT_CONVERSATION }
        val key = CompactionKey(agent, conversation)
        val id = params.text(OPERATION)?.let { key to it }
        val mine = CompletableDeferred<JsonElement>()
        val result = lock.withLock {
            id?.let { recent[it] }?.let { return@withLock it }
            if (check != null) return notReceived
            val shared = join(key, params.text("mode"), mine)
            if (id != null) recent[id] = shared
            shared
        }
        if (result === mine) finish(key, mine, execute)
        return result.await()
    }

    private fun join(key: CompactionKey, mode: String?, mine: CompletableDeferred<JsonElement>): CompletableDeferred<JsonElement> {
        val flight = active.getOrPut(key) { Flight(mode, mine) }
        require(flight.mode == mode) { "compaction_failed: Another compaction is running with a different mode." }
        return flight.answer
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
