package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectRequest
import ca.oculair.baken.data.repository.modelcontrol.ProviderSignInController
import kotlinx.coroutines.CoroutineScope

interface FirstAgentPorts {
    suspend fun pendingChat(): AgentId? = null
    suspend fun resumeProvider(): String? = null
    suspend fun providers(): List<ConnectableProvider>
    suspend fun connect(request: ProviderConnectRequest)
    fun signIn(scope: CoroutineScope): ProviderSignInController? = null
    suspend fun models(provider: String): List<SetUpModel>
    suspend fun create(name: String, model: SetUpModel, onDevice: Boolean): AgentId
    suspend fun openChat(id: AgentId)
}
