package ca.oculair.baken.data.controller.node.iroh.holder

/** Orders holder updates and replies under the host lifecycle lock. */
internal class HolderPlayback<Key>(
    private val openHolders: (Key) -> List<HolderLifecycleTurn>,
    private val releaseLocal: (Key) -> Unit,
    private val running: suspend (Key, HolderLifecycleTurn) -> Unit,
    private val ended: suspend (Key, HolderLifecycleTurn, Boolean) -> Unit,
) {
    private val remote = HolderLifecycle<Key>()

    fun restore(key: Key): HolderLifecycleTurn? {
        openHolders(key).forEach { remote.start(key, it) }
        return remote.active(key)
    }

    fun remove(key: Key): Boolean = remote.remove(key)

    suspend fun accept(
        key: Key,
        turn: HolderLifecycleTurn?,
        endOf: (Key, String) -> Boolean?,
        enqueueReply: () -> Unit,
    ) {
        if (turn == null || !remote.start(key, turn)) return enqueueReply()
        releaseLocal(key)
        if (remote.active(key) == turn) running(key, turn)
        enqueueReply()
        settle(key, endOf)
    }

    suspend fun settle(key: Key, endOf: (Key, String) -> Boolean?) {
        remote.drain(key, endOf) { turn, end ->
            ended(key, turn, end)
            remote.active(key)?.let { running(key, it) }
        }
    }
}
