package com.letta.mobile.cli.commands.movecheck

import com.letta.mobile.core.ffi.nodeIdOfSecretKey
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStores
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
import computer.iroh.presetMinimal
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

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

    private suspend fun <T> call(block: suspend (DefaultAppServerClient) -> T): T =
        connect(keyFile.readBytes(), token) { client, auth ->
            check(auth.success)
            block(client)
        }

    private suspend fun <T> connect(
        seed: ByteArray,
        credential: String,
        block: suspend (DefaultAppServerClient, AppServerInboundFrame.AuthResponse) -> T,
    ): T = supervisorScope {
        val options = when {
            direct && parsePeerAddress(address).direct.all { it.startsWith("127.0.0.1:") } -> EndpointOptions(
                preset = presetMinimal(),
                bindAddr = "127.0.0.1:0",
                relayMode = RelayMode.disabled(),
                secretKey = seed,
            )
            direct -> EndpointOptions(relayMode = RelayMode.disabled(), secretKey = seed)
            else -> EndpointOptions(relayMode = RelayMode.defaultMode(), secretKey = seed)
        }
        val endpoint = Endpoint.bind(options)
        try {
            val transport = IrohAppServerTransportAdapter(endpoint).createTransport(
                AppServerEndpoint(scheme = "iroh", address = remote), this,
            ) as IrohAppServerTransport
            try {
                transport.awaitConnectionReady()
                val client = DefaultAppServerClient(transport, requestTimeoutMs = RPC_MS, parentScope = this)
                val auth = client.auth(
                    AppServerCommand.Auth(requestId(), credential, listOf(IrohFrameCodec.FRAME_PART_CAPABILITY)),
                )
                block(client, auth)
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
        val runtime = start(client, scratch, AppServerPermissionMode.Standard)
        val evidence = if (expectRefusal) TurnEvidence.Refusal else TurnEvidence.Completion
        sendTurn(client, MoveTurnCheck(runtime, message, evidence))
    }

    /** Only the CI fixture's first fact turn runs as a newly paired device. */
    suspend fun pairedTurn(scratch: Scratch, text: String) {
        check(direct && token.isEmpty())
        val seed = IrohSecretKeyStores.generateKeyBytes()
        try {
            exercisePairing(seed, scratch, text)
        } finally {
            seed.fill(0)
        }
    }

    private suspend fun exercisePairing(seed: ByteArray, scratch: Scratch, text: String) {
        val peer = buildJsonObject { put("node_id", nodeIdOfSecretKey(seed)) }
        check(rpc("pair.peer.get", peer)["peer"] == JsonNull)
        val grant = buildJsonObject {
            put("name", "move-check-chat")
            put("capabilities", JsonArray(listOf(JsonPrimitive(IrohPeerCapabilities.CHAT_SEND))))
            put("agent_ids", JsonArray(listOf(JsonPrimitive(scratch.agent))))
        }
        val invitation = rpc("pair.invite.create", grant)
        var enrolled = false
        try {
            connect(seed, invitation.getValue("invite").jsonPrimitive.content) { _, auth ->
                check(auth.success && auth.paired == true && auth.alreadyPaired != true)
            }
            enrolled = true
            val record = rpc("pair.peer.get", peer).getValue("peer").jsonObject
            check(record["nodeId"] == peer["node_id"])
            check(record["capabilities"] == grant["capabilities"] && record["agentIds"] == grant["agent_ids"])
            // A fresh connection must rely on the enrolled identity alone, without the one-time invite.
            sendPairedFact(seed, peer, scratch, text)
        } finally {
            revokePairing(peer, invitation, enrolled)
        }
        connect(seed, "") { _, auth -> requireRevokedRedial(auth) }
    }

    private suspend fun sendPairedFact(seed: ByteArray, peer: JsonObject, scratch: Scratch, text: String) {
        connect(seed, "") { client, auth ->
            requireIdentityRedial(auth)
            val denied = client.adminRpc(AppServerCommand.AdminRpc(requestId(), "pair.peer.get", peer))
            check(!denied.success && denied.error == "forbidden")
            // Setting a permission mode is itself a conversation-management write.
            val runtime = start(client, scratch, mode = null)
            sendTurn(client, MoveTurnCheck(runtime, text, TurnEvidence.PairedFact))
        }
    }

    private suspend fun revokePairing(
        peer: JsonObject,
        invitation: JsonObject,
        enrolled: Boolean,
    ) = withContext(NonCancellable) {
        try {
            withTimeout(15.seconds) {
                val revoked = rpc("pair.peer.revoke", peer)["revoked"]
                if (enrolled) check(revoked == JsonPrimitive(true))
            }
        } finally {
            // On a failed redemption, retire the pending invite even when there was no peer to remove.
            withTimeout(15.seconds) {
                val params = buildJsonObject { put("invite_id", invitation.getValue("invite_id")) }
                rpc("pair.invite.revoke", params)
            }
        }
    }

    private suspend fun start(
        client: DefaultAppServerClient,
        scratch: Scratch,
        mode: AppServerPermissionMode?,
    ): AppServerRuntimeScope {
        val runtime = AppServerRuntimeScope(scratch.agent, scratch.conversation)
        val start = client.runtimeStart(
            AppServerCommand.RuntimeStart(
                requestId = requestId(),
                agentId = scratch.agent,
                conversationId = scratch.conversation,
                mode = mode,
                clientInfo = AppServerRuntimeStartClientInfo(name = "move-check", version = "1"),
                waitForReplay = true,
            ),
        )
        check(start.success && start.runtime?.conversationId == scratch.conversation)
        if (mode == null) check(start.runtime == runtime)
        return runtime
    }

    private suspend fun sendTurn(client: DefaultAppServerClient, turn: MoveTurnCheck) = coroutineScope {
        val terminal = async(start = CoroutineStart.UNDISPATCHED) {
            awaitTerminal(client, turn)
        }
        val input = AppServerInputMessage.userText(text = turn.text, clientMessageId = requestId())
        val accepted = client.inputAwaitingAcceptance(
            AppServerCommand.Input(
                turn.runtime, AppServerInputPayload.CreateMessage(messages = listOf(input)), requestId = requestId(),
            ),
        )
        if (turn.evidence == TurnEvidence.Refusal) {
            terminal.cancel()
            check(!accepted.accepted)
            checkNotNull(accepted.error)
        } else {
            check(accepted.accepted)
            if (turn.evidence == TurnEvidence.PairedFact) check(accepted.runtime == turn.runtime)
            val finished = terminal.await()
            if (finished.error != null || finished.stopReason == "requires_approval") {
                throw MoveTurnFailure(finished.stopReason, finished.error)
            }
            finished.stopReason
        }
    }

    private suspend fun awaitTerminal(
        client: DefaultAppServerClient,
        turn: MoveTurnCheck,
    ): AppServerInboundFrame.TurnFinished {
        val event = client.events.first { turn.observeUntilFinished(it.frame) }
        val terminal = event.frame as AppServerInboundFrame.TurnFinished
        turn.verifyTerminal(terminal)
        return terminal
    }

    private companion object {
        const val RPC_MS = 120_000L
        fun requestId(): String = UUID.randomUUID().toString()
    }
}

private enum class TurnEvidence { Completion, Refusal, PairedFact }

/** One send owns its reply evidence, even while another turn is draining on a different dial. */
private class MoveTurnCheck(
    val runtime: AppServerRuntimeScope,
    val text: String,
    val evidence: TurnEvidence,
) {
    private var replyMatched = false

    fun observeUntilFinished(frame: AppServerInboundFrame): Boolean {
        if (frame.runtime != runtime) return false
        if (evidence == TurnEvidence.PairedFact && frame is AppServerInboundFrame.StreamDelta) {
            observeReply(frame)
        }
        return frame is AppServerInboundFrame.TurnFinished
    }

    /** Only the latest assistant message in this scope can satisfy the scripted reply. */
    private fun observeReply(frame: AppServerInboundFrame.StreamDelta) {
        val delta = frame.delta as? JsonObject ?: return
        if (delta["message_type"] == JsonPrimitive("assistant_message")) {
            replyMatched = delta["content"] == JsonPrimitive("MOVE_CHECK_OK")
        }
    }

    fun verifyTerminal(terminal: AppServerInboundFrame.TurnFinished) {
        if (evidence != TurnEvidence.PairedFact) return
        if (terminal.stopReason in setOf("error", "failed", "cancelled")) {
            throw MoveTurnFailure(terminal.stopReason, terminal.error)
        }
        if (terminal.error == null && terminal.stopReason != "requires_approval") check(replyMatched)
    }
}

/** Only invite redemption sets the pairing flags. A fresh dial without a token uses the enrolled node id. */
internal fun requireIdentityRedial(auth: AppServerInboundFrame.AuthResponse) {
    check(auth.success && auth.paired != true && auth.alreadyPaired != true)
}

/** A timeout, a transport error or any other auth refusal is not evidence of revoked pairing. */
internal fun requireRevokedRedial(auth: AppServerInboundFrame.AuthResponse) {
    check(!auth.success && auth.paired != true && auth.alreadyPaired != true && auth.error == "pairing_required")
}
