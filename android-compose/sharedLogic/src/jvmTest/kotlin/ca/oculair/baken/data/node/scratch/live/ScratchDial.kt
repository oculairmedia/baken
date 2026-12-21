package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.remote.PairedRoute
import ca.oculair.baken.data.node.scratch.text
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerEndpoint
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeStartClientInfo
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import ca.oculair.baken.data.transport.iroh.IrohAppServerTransport
import ca.oculair.baken.data.transport.iroh.IrohAppServerTransportAdapter
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectionHandle
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import ca.oculair.baken.data.transport.iroh.bindLoopbackEndpoint
import ca.oculair.baken.data.transport.iroh.release
import computer.iroh.Endpoint
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal class ScratchDial(private val scope: CoroutineScope, val member: Member) {
    private val ticket = member.dir.resolve("ticket").readText()
    private lateinit var endpoint: Endpoint
    private lateinit var client: DefaultAppServerClient
    private lateinit var handle: IrohConnectionHandle
    private val channel = IrohChannelTransport(
        scope = scope,
        livenessProbeIntervalMs = 0,
        testDialer = { config ->
            val wire = IrohAppServerTransportAdapter(endpoint).createTransport(
                AppServerEndpoint(scheme = "iroh", address = ticket), scope,
            ) as IrohAppServerTransport
            wire.awaitConnectionReady()
            client = DefaultAppServerClient(wire, requestTimeoutMs = 90_000, parentScope = scope)
            val auth = client.auth(AppServerCommand.Auth(request(), "", listOf(IrohFrameCodec.FRAME_PART_CAPABILITY)))
            check(auth.success)
            IrohConnectionHandle(
                config, ticket, request(), transport = wire, serverCapabilities = auth.capabilities?.toSet(),
                close = { wire.close() },
            ).also { handle = it }
        },
    )

    suspend fun open() {
        endpoint = bindLoopbackEndpoint(secretKey = member.clientKey)
        channel.connect("iroh://$ticket", "", "scratch", "1")
        val host = route().host()
        check(host.core.hex == member.id)
        check("check" in checkNotNull(host.boundProfiles()))
    }

    fun route() = PairedRoute(channel, handle)

    suspend fun close() {
        channel.close()
        if (::endpoint.isInitialized) endpoint.release()
    }

    suspend fun create(): AppServerRuntimeScope {
        val agent = rpc("agent.create", buildJsonObject {
            put("name", "Scratch-${request()}")
            put("description", "Isolated scratch move")
            put("model", "profile/check")
        })
        val id = AgentId(agent.text("id"))
        check(route().host().currentModel(id) == "profile/check")
        val conversation = rpc("conversation.create", buildJsonObject { put("agent_id", id.value) })
        return AppServerRuntimeScope(id.value, conversation.text("id"))
    }

    private suspend fun rpc(method: String, params: JsonObject): JsonObject {
        val answer = client.adminRpc(AppServerCommand.AdminRpc(request(), method, params))
        check(answer.success) { "$method refused: ${answer.error?.substringBefore(':')?.take(80)}" }
        return checkNotNull(answer.result).jsonObject
    }

    suspend fun attach(runtime: AppServerRuntimeScope) {
        val started = client.runtimeStart(AppServerCommand.RuntimeStart(
            requestId = request(), agentId = runtime.agentId, conversationId = runtime.conversationId,
            mode = AppServerPermissionMode.Standard, clientInfo = AppServerRuntimeStartClientInfo(name = "scratch", version = "1"),
            waitForReplay = true,
        ))
        check(started.success && started.runtime == runtime)
    }

    suspend fun input(runtime: AppServerRuntimeScope, text: String) = client.inputAwaitingAcceptance(
        AppServerCommand.Input(
            runtime, AppServerInputPayload.CreateMessage(messages = listOf(AppServerInputMessage.userText(text, request()))),
            requestId = request(),
        ),
    )

    suspend fun turn(runtime: AppServerRuntimeScope, text: String) = coroutineScope {
        val done = async(start = CoroutineStart.UNDISPATCHED) {
            client.events.first { it.frame is AppServerInboundFrame.TurnFinished && it.frame.runtime == runtime }.frame
        }
        check(input(runtime, text).accepted)
        val terminal = done.await() as AppServerInboundFrame.TurnFinished
        check(terminal.error == null && terminal.stopReason != "requires_approval") { "Turn ended: ${terminal.stopReason}" }
    }

    private fun request() = UUID.randomUUID().toString()
}
