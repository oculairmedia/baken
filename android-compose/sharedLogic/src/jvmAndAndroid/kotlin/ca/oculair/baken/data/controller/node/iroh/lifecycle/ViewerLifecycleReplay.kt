package ca.oculair.baken.data.controller.node.iroh.lifecycle

import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.serialization.json.JsonObject

/** Replays the current snapshot to a new viewer while the host holds its lifecycle lock. */
internal class ViewerLifecycleReplay<Viewer>(
    private val state: MutableMap<AppServerRuntimeScope, JsonObject>,
    private val heldAway: suspend (AppServerRuntimeScope) -> Boolean,
    private val restore: (AppServerRuntimeScope) -> JsonObject,
    private val unknown: JsonObject,
    private val send: (Viewer, AppServerRuntimeScope, JsonObject) -> Unit,
    private val sync: suspend (AppServerRuntimeScope) -> Unit,
) {
    suspend fun replay(conversation: ConversationId, viewer: Viewer, agent: String?): Boolean {
        val key = agent?.let { AppServerRuntimeScope(it, conversation.value) }
            ?: state.keys.singleOrNull { it.conversationId == conversation.value } ?: return false
        if (key !in state && heldAway(key)) {
            state[key] = restore(key)
        }
        val fields = state.getOrPut(key) { unknown }
        send(viewer, key, fields)
        if (fields == unknown) sync(key)
        return true
    }
}
