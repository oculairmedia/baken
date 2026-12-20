package ca.oculair.baken.data.node.reattach

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Optional capability of one authenticated execution picker factory. */
interface ConversationHolderSource {
    /** No dial until a destination is explicitly selected. */
    fun holder(agentId: String, conversationId: String, scope: CoroutineScope): ConversationHolder?
}

/** A conversation-scoped attachment. Selection never submits input. */
interface ConversationHolder {
    val state: StateFlow<HolderPrompt?>
    fun select(endpoint: String)
    fun detach()
    fun send(text: String, accepted: () -> Unit)
}

/** Only confirmed endpoint ids, not addresses or credentials, leave the session. */
class HolderPrompt(
    val endpoints: List<String>,
    val selected: String? = null,
    val busy: Boolean = false,
    val error: Boolean = false,
    val refusedDraft: String? = null,
)
