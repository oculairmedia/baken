package ca.oculair.baken.data.controller.node.iroh.holder

import ca.oculair.baken.data.controller.node.iroh.IDLE
import ca.oculair.baken.data.controller.node.iroh.ended
import ca.oculair.baken.data.controller.node.iroh.holderLifecycleTurn
import ca.oculair.baken.data.controller.node.iroh.running
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.serialization.json.JsonObject

/** Orders holder updates and replies under the host lifecycle lock. */
internal class HolderPlayback(
    private val openHolders: (AppServerRuntimeScope) -> List<HolderLifecycleTurn>,
    private val releaseLocal: (AppServerRuntimeScope) -> Unit,
    private val publish: suspend (AppServerRuntimeScope, JsonObject) -> Unit,
    private val rememberIdle: (AppServerRuntimeScope) -> Unit,
) {
    private val remote = HolderLifecycle<AppServerRuntimeScope>()

    fun restore(key: AppServerRuntimeScope): JsonObject {
        openHolders(key).forEach { remote.start(key, it) }
        return remote.active(key)?.running() ?: IDLE
    }

    fun remove(key: AppServerRuntimeScope): Boolean = remote.remove(key)

    suspend fun accept(
        input: AppServerCommand.Input,
        endOf: (AppServerRuntimeScope, String) -> Boolean?,
        enqueueReply: () -> Unit,
    ) {
        val turn = input.holderLifecycleTurn() ?: return enqueueReply()
        val key = input.runtime.copy(actingUserId = null)
        if (!remote.start(key, turn)) return enqueueReply()
        releaseLocal(key)
        if (remote.active(key) == turn) publish(key, turn.running())
        enqueueReply()
        settle(key, endOf)
    }

    suspend fun settle(key: AppServerRuntimeScope, endOf: (AppServerRuntimeScope, String) -> Boolean?) {
        remote.drain(key, endOf) { turn, end ->
            publish(key, turn.ended(key, end))
            rememberIdle(key)
            remote.active(key)?.let { publish(key, it.running()) }
        }
    }
}
