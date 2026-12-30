package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.holder.HolderPlayback
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.serialization.json.JsonObject

/** Replays the current snapshot to a new viewer while the host holds its lifecycle lock. */
internal class ViewerLifecycleReplay(
    private val state: MutableMap<AppServerRuntimeScope, JsonObject>,
    private val heldAway: suspend (AppServerRuntimeScope) -> Boolean,
    private val playback: HolderPlayback<AppServerRuntimeScope>,
    private val send: (ViewerHandle, AppServerRuntimeScope, JsonObject) -> Unit,
    private val sync: suspend (AppServerRuntimeScope) -> Unit,
) {
    suspend fun replay(conversation: ConversationId, viewer: ViewerHandle, agent: String?): Boolean {
        val key = agent?.let { AppServerRuntimeScope(it, conversation.value) }
            ?: state.keys.singleOrNull { it.conversationId == conversation.value } ?: return false
        if (key !in state && heldAway(key)) {
            state[key] = playback.restore(key)?.running() ?: IDLE
        }
        val fields = state.getOrPut(key) { UNKNOWN }
        send(viewer, key, fields)
        if (fields == UNKNOWN) sync(key)
        return true
    }
}
