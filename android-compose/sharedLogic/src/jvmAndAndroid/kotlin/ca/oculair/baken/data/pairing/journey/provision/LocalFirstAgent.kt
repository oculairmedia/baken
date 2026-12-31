package ca.oculair.baken.data.pairing.journey.provision

import ca.oculair.baken.data.pairing.journey.FirstAgentPorts
import ca.oculair.baken.data.pairing.journey.SetUpModel

import ca.oculair.baken.data.chat.runtime.AgentConversationPage
import ca.oculair.baken.data.model.AgentCreateParams
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.repository.appserver.AppServerLocalAdminGateway
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import ca.oculair.baken.data.repository.modelcontrol.ModelControlSession
import ca.oculair.baken.data.repository.modelcontrol.ProviderCatalogComposer
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectMethod
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectRequest
import ca.oculair.baken.data.repository.modelcontrol.ProviderSettingsLists
import ca.oculair.baken.data.repository.modelcontrol.ProviderSignInController
import ca.oculair.baken.data.repository.modelcontrol.connectMethodOn
import ca.oculair.baken.data.repository.modelcontrol.defaultProviderOAuthHttp
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.transport.appserver.AppServerReadinessExpectation
import ca.oculair.baken.data.transport.appserver.AppServerWebSocketDial
import ca.oculair.baken.data.transport.iroh.DirectAppServerDial
import ca.oculair.baken.data.transport.iroh.directDialRouter
import ca.oculair.baken.data.transport.iroh.openDirectAppServerDial
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Dial the bundled server directly: no active backend until a conversation exists. */
class LocalFirstAgent(
    private val host: LocalAppServerHost,
    private val directory: suspend () -> File,
    private val checkpoint: File,
    private val prepare: suspend (SetUpModel, Boolean) -> String,
    private val finish: suspend (AgentId, ConversationId) -> Unit,
) : FirstAgentPorts {
    private val session = ModelControlSession(AdminRpcInvoker { method, params ->
        dial { connection ->
            val reply = connection.adminRpc(method, "", params.toString())
            check(reply.success)
            reply.result
        }
    })

    private val receipt = checkpoint.resolveSibling("setup-agent")
    private var prepared = false

    override suspend fun pendingChat(): AgentId? = withContext(Dispatchers.IO) {
        runCatching { receipt.readLines().first().takeIf(String::isNotBlank)?.let(::AgentId) }.getOrNull()
    }

    override suspend fun resumeProvider(): String? = withContext(Dispatchers.IO) {
        runCatching { checkpoint.readText().takeIf(String::isNotBlank) }.getOrNull()
    }

    override fun signIn(scope: CoroutineScope): ProviderSignInController? = defaultProviderOAuthHttp()?.let {
        ProviderSignInController(scope, it, session.providers, session.catalog)
    }

    override suspend fun providers(): List<ConnectableProvider> {
        val lists = ProviderSettingsLists.of(session.providers.refresh())
        val oauth = defaultProviderOAuthHttp() != null
        return lists.connected + lists.accounts.filter { it.connectMethodOn(oauth) == ProviderConnectMethod.SIGN_IN } + lists.other
    }

    override suspend fun connect(request: ProviderConnectRequest) {
        val result = session.providers.connect(request)
        check(result.providers.any { it.id == request.providerId && it.isConnected })
    }

    override suspend fun models(provider: String): List<SetUpModel> {
        val connected = session.providers.refresh()
        check(connected.any { it.id == provider && it.isConnected })
        withContext(Dispatchers.IO) {
            checkpoint.parentFile?.mkdirs()
            checkpoint.writeText(provider)
        }
        val sections = ProviderCatalogComposer.compose(connected, session.catalog.refresh(force = true))
        return sections.single { it.provider?.id == provider }.models.map {
            SetUpModel(it.handle.value, it.handle.value, 0, SetUpModel.State.Ready)
        }
    }

    override suspend fun create(name: String, model: SetUpModel, onDevice: Boolean): AgentId {
        pendingChat()?.let { return it }
        val handle = prepare(model, onDevice)
        val id = admin { it.createAgent(AgentCreateParams(name = name, model = handle)).id }
        prepared = true
        withContext(Dispatchers.IO) {
            receipt.parentFile?.mkdirs()
            receipt.writeText(listOf(id.value, onDevice.toString(), model.id).joinToString("\n"))
        }
        return id
    }

    override suspend fun openChat(id: AgentId) {
        if (!prepared) {
            val (_, local, model) = withContext(Dispatchers.IO) { receipt.readLines() }
            prepare(SetUpModel(model, model, 0, SetUpModel.State.Ready), local.toBooleanStrict())
            prepared = true
        }
        val chat = admin {
            it.listAgentConversations(AgentConversationPage(id)).firstOrNull() ?: it.createConversation(id, null)
        }
        finish(id, chat.id)
        withContext(Dispatchers.IO) {
            checkpoint.delete()
            receipt.delete()
        }
    }

    private suspend fun <T> admin(run: suspend (AppServerLocalAdminGateway) -> T) = dial {
        run(AppServerLocalAdminGateway(it.client) { operation -> "$operation-${UUID.randomUUID()}" })
    }

    private suspend fun <T> dial(run: suspend (DirectAppServerDial) -> T): T = coroutineScope {
        val root = directory()
        val lease = host.acquire()
        val target = AppServerWebSocketDial(lease.serverUrl, lease.bearerToken, AppServerReadinessExpectation.LocalBackend,
            requestTimeoutMs = REQUEST_TIMEOUT_MS)
        val connection = openDirectAppServerDial(target, this, directDialRouter(root.absolutePath), lease::close)
        try {
            run(connection)
        } finally {
            withContext(NonCancellable) { connection.close("Setup request finished") }
        }
    }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 90_000L
    }
}
