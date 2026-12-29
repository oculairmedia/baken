package ca.oculair.baken.data.controller.node.iroh.holder

/** Holder state is accessed only under the lifecycle mutex. */
internal class HolderLifecycle<Key> {
    private val active = mutableMapOf<Key, ArrayDeque<HolderLifecycleTurn>>()
    private val latest = mutableMapOf<Key, String>()

    fun start(key: Key, turn: HolderLifecycleTurn): Boolean {
        val turns = active.getOrPut(key) { ArrayDeque() }
        if (latest[key] == turn.id || turns.any { it.id == turn.id }) return false
        latest[key] = turn.id
        turns.addLast(turn)
        return true
    }

    fun active(key: Key) = active[key]?.firstOrNull()
    fun finish(key: Key) {
        val turns = active[key] ?: return
        turns.removeFirst()
        if (turns.isEmpty()) active.remove(key)
    }
    suspend fun drain(
        key: Key,
        endOf: (Key, String) -> Boolean?,
        emit: suspend (HolderLifecycleTurn, Boolean) -> Unit,
    ) {
        while (true) {
            val turn = active(key) ?: return
            val end = endOf(key, turn.id) ?: return
            finish(key)
            emit(turn, end)
        }
    }

    fun remove(key: Key): Boolean {
        active.remove(key)
        return latest.remove(key) != null
    }
}

internal data class HolderLifecycleTurn(val id: String, val client: String)
