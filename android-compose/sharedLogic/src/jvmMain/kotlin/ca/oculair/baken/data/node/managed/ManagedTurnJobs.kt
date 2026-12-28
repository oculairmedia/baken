package ca.oculair.baken.data.node.managed

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll

internal enum class ManagedOperation { ASK, FETCH }

/** The managed pipe owns this registry; workers only complete their own deferred reply. */
internal class ManagedTurnJobs(private val scope: CoroutineScope) {
    private data class Entry(val operation: ManagedOperation, val reply: Deferred<String>)

    private val entries = linkedMapOf<Long, Entry>()
    private var next = 1L

    fun start(operation: ManagedOperation, action: suspend () -> String): String {
        if (entries.values.any { it.operation == operation && !it.reply.isCompleted }) return "refused: busy"
        if (entries.size == MAX_RESULTS) {
            val expired = entries.entries.first { it.value.reply.isCompleted }
            entries.remove(expired.key)
        }
        val number = next++
        entries[number] = Entry(operation, scope.async { managedTurnReply(action) })
        return "started $number\nok"
    }

    suspend fun result(number: Long): String {
        val reply = entries[number]?.reply ?: return "refused: unknown result"
        if (!reply.isCompleted) return "running\nok"
        entries.remove(number)
        return reply.await()
    }

    suspend fun stop(): String {
        val waiting = entries.values.map { it.reply }.filterNot { it.isCompleted }
        entries.clear()
        waiting.forEach { it.cancel() }
        waiting.joinAll()
        return if (waiting.isEmpty()) "ok" else "stopped waiting; remote requests are not cancelled\nok"
    }

    private companion object {
        const val MAX_RESULTS = 16
    }
}
