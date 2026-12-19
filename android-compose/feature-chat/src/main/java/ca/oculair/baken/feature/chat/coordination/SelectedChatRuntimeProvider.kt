package ca.oculair.baken.feature.chat.coordination

import ca.oculair.baken.feature.chat.screen.ChatPagingPresentation
import kotlinx.coroutines.CoroutineScope

/** App supplies captured backend storage/transport ownership for the canonical timeline. */
interface SelectedChatRuntimeProvider {
    /** Each subscription owns its runtime handles; null only while no session graph is captured. */
    fun runtimes(agentId: String): kotlinx.coroutines.flow.StateFlow<SelectedChatRuntime?>
}

interface SelectedChatRuntime {
    val generation: Long
    val config: ca.oculair.baken.data.model.LettaConfig
    val descriptor: ca.oculair.baken.runtime.BackendDescriptor
    val scope: CoroutineScope
    val writer: ca.oculair.baken.data.timeline.api.TimelineExternalTransportWriter
    /** Binds [conversationId] to the canonical ledger before a send writes it. Errors propagate. */
    suspend fun ready(conversationId: String)
    suspend fun open(conversationId: String, target: String?, scope: CoroutineScope): ChatPagingPresentation
    suspend fun retire()
}
