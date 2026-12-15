package com.letta.mobile.cli.commands.movecheck

import com.letta.mobile.data.node.core.parsePeerAddress
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerEndpoint
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerInputMessage
import com.letta.mobile.data.transport.appserver.AppServerInputPayload
import com.letta.mobile.data.transport.appserver.AppServerPermissionMode
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.data.transport.appserver.AppServerRuntimeStartClientInfo
import com.letta.mobile.data.transport.appserver.DefaultAppServerClient
import com.letta.mobile.data.transport.iroh.IrohAppServerTransport
import com.letta.mobile.data.transport.iroh.IrohAppServerTransportAdapter
import com.letta.mobile.data.transport.iroh.IrohFrameCodec
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Per-operation endpoints deliberately cannot inherit an earlier dial's address cache. */
internal class MoveDial(
    private val address: String,
    private val keyFile: File,
    private val token: String,
    private val direct: Boolean,
) {
    private val remote by lazy {
        val peer = parsePeerAddress(address)
        if (direct) {
            check(peer.direct.isNotEmpty() && peer.relay == null)
            peer.nodeId + "@" + peer.direct.joinToString(",")
        } else {
            peer.nodeId
        }
    }

    private suspend fun <T> call(block: suspend (DefaultAppServerClient) -> T): T = supervisorScope {
        val mode = if (direct) RelayMode.disabled() else RelayMode.defaultMode()
        val endpoint = Endpoint.bind(EndpointOptions(relayMode = mode, secretKey = keyFile.readBytes()))
        try {
            val transport = IrohAppServerTransportAdapter(endpoint).createTransport(
                AppServerEndpoint(scheme = "iroh", address = remote), this,
            ) as IrohAppServerTransport
            try {
                transport.awaitConnectionReady()
                val client = DefaultAppServerClient(transport, requestTimeoutMs = RPC_MS, parentScope = this)
                check(client.auth(AppServerCommand.Auth(requestId(), token, listOf(IrohFrameCodec.FRAME_PART_CAPABILITY))).success)
                block(client)
            } finally {
                withContext(NonCancellable) { transport.close() }
            }
        } finally {
            coroutineContext.cancelChildren()
            withContext(NonCancellable) { endpoint.close() }
        }
    }

    suspend fun rpc(method: String, params: JsonObject): JsonObject = call { client ->
        val command = AppServerCommand.AdminRpc(requestId(), method, params)
        val response = client.adminRpc(command)
        check(response.success) { "Admin refusal for $method" }
        checkNotNull(response.result).jsonObject
    }

    suspend fun move(params: JsonObject): JsonObject = call { client ->
        coroutineScope {
            val command = AppServerCommand.AdminRpc(requestId(), "node.agent.move", params)
            val wire = async(start = CoroutineStart.UNDISPATCHED) {
                client.events.first { it.raw["request_id"]?.jsonPrimitive?.content == command.requestId }.raw
            }
            val response = client.adminRpc(command)
            if (!response.success) {
                val refusal = MoveRefusal(wire.await())
                if (response.error == "move_aborted" && refusal.reason == "quiesce_timeout") throw QuiesceTimeout()
                throw refusal
            }
            wire.cancel()
            checkNotNull(response.result).jsonObject
        }
    }

    suspend fun send(scratch: Scratch, message: String, expectRefusal: Boolean): String = call { client ->
        val runtime = AppServerRuntimeScope(scratch.agent, scratch.conversation)
        val start = client.runtimeStart(
            AppServerCommand.RuntimeStart(
                requestId = requestId(),
                agentId = scratch.agent,
                conversationId = scratch.conversation,
                mode = AppServerPermissionMode.Standard,
                clientInfo = AppServerRuntimeStartClientInfo(name = "move-check", version = "1"),
                waitForReplay = true,
            ),
        )
        check(start.success && start.runtime?.conversationId == scratch.conversation)
        sendTurn(client, runtime, message, expectRefusal)
    }

    private suspend fun sendTurn(
        client: DefaultAppServerClient,
        runtime: AppServerRuntimeScope,
        text: String,
        expectRefusal: Boolean,
    ) = coroutineScope {
        val terminal = async(start = CoroutineStart.UNDISPATCHED) {
            client.events.first { it.frame is AppServerInboundFrame.TurnFinished && it.frame.runtime == runtime }
                .frame as AppServerInboundFrame.TurnFinished
        }
        val input = AppServerInputMessage.userText(text = text, clientMessageId = requestId())
        val accepted = client.inputAwaitingAcceptance(
            AppServerCommand.Input(
                runtime, AppServerInputPayload.CreateMessage(messages = listOf(input)), requestId = requestId(),
            ),
        )
        if (expectRefusal) {
            terminal.cancel()
            check(!accepted.accepted)
            checkNotNull(accepted.error)
        } else {
            check(accepted.accepted)
            val finished = terminal.await()
            if (finished.error != null || finished.stopReason == "requires_approval") {
                throw MoveTurnFailure(finished.stopReason, finished.error)
            }
            finished.stopReason
        }
    }

    private companion object {
        const val RPC_MS = 120_000L
        fun requestId(): String = UUID.randomUUID().toString()
    }
}
