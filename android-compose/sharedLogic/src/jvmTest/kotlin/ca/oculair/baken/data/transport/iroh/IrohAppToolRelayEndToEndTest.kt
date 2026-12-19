package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.controller.extras.identity.ToolCallScope
import ca.oculair.baken.data.controller.extras.verifiedToolCaller
import ca.oculair.baken.data.controller.extras.ExternalToolResult
import ca.oculair.baken.data.controller.extras.relay.AppToolCallRequest
import ca.oculair.baken.data.controller.extras.relay.AppToolCallResult
import ca.oculair.baken.data.controller.extras.relay.AppToolCallScope
import ca.oculair.baken.data.controller.extras.relay.AppToolRelayAnswerer
import ca.oculair.baken.data.controller.extras.relay.AppToolRelayHost
import ca.oculair.baken.data.controller.extras.relay.AppToolRelayResponder
import ca.oculair.baken.data.controller.node.FakeAppServerController
import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.node.serveIrohCarrierLink
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutRelay
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerEndpoint
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The app-tool relay over real loopback QUIC: an in-process [IrohNodeEndpoint] with the relay
 * attached, and an app dialing it the way desktop and Android do ([IrohAppServerTransportAdapter],
 * auth, runtime_start). A host call to `shell_layout` reaches the app's tool with the host's caller
 * and comes back; an app built without the relay is never sent one.
 *
 * Relays are disabled on both ends, so the dial never leaves this machine: it runs in the default jvmTest.
 */
class IrohAppToolRelayEndToEndTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val caller = verifiedToolCaller(ToolCallScope(agentId = AGENT, conversationId = CONVERSATION, toolCallId = "tc-e2e"))
    private val input = buildJsonObject { put("action", "get") }

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    /** Stands in for the app's shell_layout answerer and records what it was asked. */
    private class RecordingAnswerer : AppToolRelayAnswerer {
        val requests = mutableListOf<AppToolCallRequest>()

        override suspend fun answer(request: AppToolCallRequest): AppToolCallResult {
            requests += request
            return AppToolCallResult("""{"lanes":{}}""")
        }
    }

    @Test
    fun aHostCallReachesTheViewingAppsToolAndReturnsItsAnswer() = runBlocking {
        val relay = ShellLayoutRelay.host(timeout = 10.seconds)
        val ticket = startHost(relay)
        val answerer = RecordingAnswerer()
        connectApp(ticket, AppToolRelayResponder { answerer })

        val result = withTimeout(20.seconds) { ShellLayoutRelay.hostTools(relay).single().invoke(input, caller) }

        assertEquals(ExternalToolResult.Success("""{"lanes":{}}"""), result)
        val request = answerer.requests.single()
        assertEquals("shell_layout", request.toolName)
        assertEquals(input, request.input)
        assertEquals(AppToolCallScope(AGENT, CONVERSATION, "tc-e2e"), request.scope)
    }

    @Test
    fun anAppWithoutTheRelayIsNeverSentACall() = runBlocking {
        val relay = ShellLayoutRelay.host(timeout = 10.seconds)
        val ticket = startHost(relay)
        connectApp(ticket, responder = null)

        val result = withTimeout(20.seconds) { ShellLayoutRelay.hostTools(relay).single().invoke(input, caller) }

        assertTrue(assertIs<ExternalToolResult.Error>(result).error.startsWith("No app is showing this conversation"))
    }

    private suspend fun startHost(relay: AppToolRelayHost): String {
        val server = IrohNodeEndpoint(
            binding = loopbackHostBinding(),
            appServerLinks = ::serveIrohCarrierLink,
            scope = scope,
            authPolicy = IrohAuthPolicy.InsecureAnonymousForTestOnly,
        )
        server.attachAppToolRelay(relay)
        server.create()
        // A host whose runtimes start and run nothing: the relay is what is under test.
        server.start(FakeAppServerController())
        return server.ticketString()
    }

    /** Dials, signs in and starts the conversation's runtime, which makes this app its viewer. */
    private suspend fun connectApp(ticket: String, responder: AppToolRelayResponder?) {
        val endpoint = bindLoopbackEndpoint()
        val transport = IrohAppServerTransportAdapter(endpoint, appToolRelay = responder).createTransport(
            endpoint = AppServerEndpoint(scheme = "iroh", address = ticket),
            scope = scope,
        ) as IrohAppServerTransport
        withTimeout(20.seconds) { transport.awaitConnectionReady() }
        val client = DefaultAppServerClient(transport, parentScope = scope)
        val auth = client.auth(
            AppServerCommand.Auth(requestId = "auth-e2e", token = "", capabilities = listOf(IrohFrameCodec.FRAME_PART_CAPABILITY)),
        )
        assertTrue(auth.success, "auth: ${auth.error}")
        val started = client.runtimeStart(
            AppServerCommand.RuntimeStart(requestId = "start-e2e", agentId = AGENT, conversationId = CONVERSATION),
        )
        assertTrue(started.success, "runtime_start: ${started.error}")
    }

    private companion object {
        const val AGENT = "agent-relay-e2e"
        const val CONVERSATION = "conv-relay-e2e"
    }
}
