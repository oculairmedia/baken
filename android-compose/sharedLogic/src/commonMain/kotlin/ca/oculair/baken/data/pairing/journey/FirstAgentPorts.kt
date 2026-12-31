package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectRequest
import ca.oculair.baken.data.repository.modelcontrol.ProviderSignInController
import kotlinx.coroutines.CoroutineScope

/** Platform operations for creating the first agent and activating its backend. */
interface FirstAgentPorts {
    /** Whether this build can complete browser sign-in. */
    val supportsSignIn: Boolean get() = false
    /** Find the previously created agent that still needs activation. */
    suspend fun pendingChat(): AgentId? = null
    /** Provider to resume after setup stopped before model selection. */
    suspend fun resumeProvider(): String? = null
    /** Read the host provider catalog. */
    suspend fun providers(): List<ConnectableProvider>
    /** Store credentials; local keys are verified only when the user sends. */
    suspend fun connect(request: ProviderConnectRequest)
    /** Bind interactive provider authentication to the supplied scope. */
    fun signIn(scope: CoroutineScope): ProviderSignInController? = null
    /** Return model choices for one saved provider. */
    suspend fun models(provider: String): List<SetUpModel>
    /** Call [committing] immediately before creation can affect the remote roster. */
    suspend fun create(name: String, model: SetUpModel, onDevice: Boolean, committing: () -> Unit): AgentId
    /** Activate the backend and open this agent’s conversation. */
    suspend fun openChat(id: AgentId)
    /** Activate without depending on a model file or conversation. */
    suspend fun goHome(id: AgentId)
}
