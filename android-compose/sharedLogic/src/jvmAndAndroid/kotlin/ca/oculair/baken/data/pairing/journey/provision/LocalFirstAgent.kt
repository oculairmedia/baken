package ca.oculair.baken.data.pairing.journey.provision

import ca.oculair.baken.data.pairing.journey.FirstAgentPorts
import ca.oculair.baken.data.pairing.journey.SetUpModel

import ca.oculair.baken.data.chat.runtime.AgentConversationPage
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.repository.appserver.AppServerLocalAdminGateway
import ca.oculair.baken.data.repository.appserver.DefaultAppServerLocalRepositoryTransport
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import ca.oculair.baken.data.repository.modelcontrol.ModelControlSession
import ca.oculair.baken.data.repository.modelcontrol.ProviderCatalogComposer
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectRequest
import ca.oculair.baken.data.repository.modelcontrol.ProviderSignInController
import ca.oculair.baken.data.repository.modelcontrol.defaultProviderOAuthHttp
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.transport.appserver.AppServerReadinessExpectation
import ca.oculair.baken.data.transport.appserver.AppServerWebSocketDial
import ca.oculair.baken.data.transport.iroh.DirectAppServerDial
import ca.oculair.baken.data.transport.iroh.directDialRouter
import ca.oculair.baken.data.transport.iroh.openDirectAppServerDial
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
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
    private val finish: suspend (AgentId, ConversationId?) -> Unit,
) : FirstAgentPorts {
    private val session = ModelControlSession(AdminRpcInvoker { method, params ->
        dial { connection ->
            val reply = connection.adminRpc(method, "", params.toString())
            check(reply.success)
            reply.result
        }
    })

    private val journal = FirstAgentJournal(checkpoint.resolveSibling("setup-agent.json"))
    private var prepared: AgentId? = null

    override suspend fun pendingChat(): AgentId? = try {
        journal.resume {
            dial { connection -> DefaultAppServerLocalRepositoryTransport({ connection.client }, ::requestId).listAgents() }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Leave the intent for create() to reconcile when the server can be reached again.
        null
    }

    override suspend fun resumeProvider(): String? = withContext(Dispatchers.IO) {
        checkpoint.setupProvider()
    }

    override fun signIn(scope: CoroutineScope): ProviderSignInController? = defaultProviderOAuthHttp()?.let {
        ProviderSignInController(scope, it, session.providers, session.catalog)
    }

    override val supportsSignIn: Boolean get() = defaultProviderOAuthHttp() != null
    override suspend fun providers(): List<ConnectableProvider> = session.providers.refresh()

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
            SetUpModel(it.handle.value, it.model.model.displayName.ifBlank { it.handle.value }, 0, SetUpModel.State.Ready)
        }
    }

    override suspend fun create(name: String, model: SetUpModel, onDevice: Boolean, committing: () -> Unit): AgentId {
        return dial { connection ->
            val transport = DefaultAppServerLocalRepositoryTransport({ connection.client }, ::requestId)
            val admin = AppServerLocalAdminGateway(connection.client, ::requestId)
            journal.create(SetupRequest(name, model, onDevice), transport::listAgents) { intent ->
                val choice = SetUpModel(intent.model, intent.model, 0, SetUpModel.State.Ready)
                val handle = prepare(choice, intent.local)
                committing()
                withContext(NonCancellable) { admin.createAgent(intent.params(handle)).id.also { prepared = it } }
            }
        }
    }

    override suspend fun openChat(id: AgentId) {
        restoreModel(id)
        val chat = admin {
            it.listAgentConversations(AgentConversationPage(id)).firstOrNull() ?: it.createConversation(id, null)
        }
        activate(id, chat.id)
    }

    override suspend fun goHome(id: AgentId) {
        // Home needs the bundled server, not a model file or an open conversation.
        activate(id, null)
    }

    private suspend fun restoreModel(id: AgentId) {
        if (prepared == id) return
        val pending = checkNotNull(journal.read())
        check(pending.id == id.value)
        prepare(SetUpModel(pending.model, pending.model, 0, SetUpModel.State.Ready), pending.local)
        prepared = id
    }

    private suspend fun activate(id: AgentId, conversation: ConversationId?) {
        finish(id, conversation)
        withContext(Dispatchers.IO) { checkpoint.delete() }
        journal.clear()
    }

    private fun requestId(operation: String) = "$operation-${UUID.randomUUID()}"

    private suspend fun <T> admin(run: suspend (AppServerLocalAdminGateway) -> T) = dial {
        run(AppServerLocalAdminGateway(it.client, ::requestId))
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
