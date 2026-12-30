package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.serialization.json.JsonObject

/** Replays the current snapshot to a new viewer while the host holds its lifecycle lock. */
internal suspend fun MutableMap<AppServerRuntimeScope, JsonObject>.replayLifecycle(
    conversation: ConversationId,
    viewer: ViewerHandle,
    agent: String?,
    heldAway: suspend (AppServerRuntimeScope) -> Boolean,
    restore: (AppServerRuntimeScope) -> JsonObject,
    send: (ViewerHandle, AppServerRuntimeScope, JsonObject) -> Unit,
    sync: suspend (AppServerRuntimeScope) -> Unit,
): Boolean {
    val key = agent?.let { AppServerRuntimeScope(it, conversation.value) }
        ?: this.keys.singleOrNull { it.conversationId == conversation.value } ?: return false
    if (key !in this && heldAway(key)) {
        this[key] = restore(key)
    }
    val fields = this.getOrPut(key) { UNKNOWN }
    send(viewer, key, fields)
    if (fields == UNKNOWN) sync(key)
    return true
}
