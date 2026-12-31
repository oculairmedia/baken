package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectRequest
import ca.oculair.baken.data.repository.modelcontrol.ProviderSignInController
import kotlinx.coroutines.CoroutineScope

interface FirstAgentPorts {
    val supportsSignIn: Boolean get() = false
    suspend fun pendingChat(): AgentId? = null
    suspend fun resumeProvider(): String? = null
    suspend fun providers(): List<ConnectableProvider>
    suspend fun connect(request: ProviderConnectRequest)
    fun signIn(scope: CoroutineScope): ProviderSignInController? = null
    suspend fun models(provider: String): List<SetUpModel>
    /** Call [committing] immediately before creation can affect the remote roster. */
    suspend fun create(name: String, model: SetUpModel, onDevice: Boolean, committing: () -> Unit): AgentId
    suspend fun openChat(id: AgentId)
    suspend fun goHome(id: AgentId)
}
