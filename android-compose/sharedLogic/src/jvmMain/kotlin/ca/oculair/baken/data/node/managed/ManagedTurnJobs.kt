package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.managed.turn.HolderTurnResult
import kotlinx.coroutines.CancellationException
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
        entries[number] = Entry(operation, scope.async { reply(action) })
        return "started $number\nok"
    }

    // The scope is the host's: a failure that escaped here would end the whole server.
    private suspend fun reply(action: suspend () -> String): String = try {
        managedTurnReply(action)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        managedReply(HolderTurnResult.Unknown("operation failed, outcome unknown"))
    }

    suspend fun result(number: Long): String {
        val reply = entries[number]?.reply ?: return "refused: unknown result"
        if (!reply.isCompleted) return "running\nok"
        entries.remove(number)
        return reply.await()
    }

    suspend fun stop(): String {
        val running = entries.filterValues { !it.reply.isCompleted }
        entries.keys.removeAll(running.keys)
        val waiting = running.values.map { it.reply }
        waiting.forEach { it.cancel() }
        waiting.joinAll()
        return if (waiting.isEmpty()) "ok" else "stopped waiting; remote requests are not cancelled\nok"
    }

    private companion object {
        const val MAX_RESULTS = 16
    }
}
