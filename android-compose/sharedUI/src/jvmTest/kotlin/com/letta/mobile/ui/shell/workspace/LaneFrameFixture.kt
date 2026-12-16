package com.letta.mobile.ui.shell.workspace

import com.letta.mobile.data.chat.conversations.ConversationLaneSession
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.repository.iroh.IrohAdminRpcChatGateway
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.data.timeline.TimelineSyncLoop
import com.letta.mobile.data.transport.ChannelTransportState
import com.letta.mobile.data.transport.ServerFrame
import com.letta.mobile.data.transport.ServerFrameSerializer
import com.letta.mobile.data.transport.TransportFrameEvent
import com.letta.mobile.data.transport.api.IChannelTransport
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonArray

/** Synthetic socket input exercises the bridge, gateway and timeline; it is not A2A producer evidence. */
internal class LaneFrameFixture : AutoCloseable {
    val agent = AgentId("recipient")
    val home = ConversationId("home")
    val inbox = ConversationId("inbox")
    val frames = MutableSharedFlow<TransportFrameEvent>(extraBufferCapacity = 32)
    private val events = MutableSharedFlow<ServerFrame>()
    private val state = MutableStateFlow<ChannelTransportState>(ChannelTransportState.Connected("test", "test", null))
    private val channel = Proxy.newProxyInstance(
        IChannelTransport::class.java.classLoader, arrayOf(IChannelTransport::class.java),
    ) { _, method, arguments ->
        when (method.name) {
            "getState" -> state
            "getFrameEvents" -> frames
            "getEvents" -> events
            "adminRpc" -> {
                val args = requireNotNull(arguments)
                check(args[0] == "message.list")
                check(args[1] in setOf(
                    "/v1/conversations/inbox/messages?limit=100&order=asc",
                    "/v1/conversations/another-inbox/messages?limit=100&order=asc",
                ))
                AppServerInboundFrame.AdminRpcResponse("read", true, JsonArray(emptyList()))
            }
            else -> error("Unexpected socket operation: ${method.name}")
        }
    } as IChannelTransport
    val gateway = IrohAdminRpcChatGateway(channel)
    val settings = InMemorySecureSettingsStore()
    val session = ConversationLaneSession(gateway, settings, "fixture", generation = 1L)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val homeLoop = TimelineSyncLoop(gateway, home.value, scope, agentId = agent.value)

    fun emit(conversation: ConversationId, content: String, key: String, clientId: String = key) = runBlocking {
        val wire = buildJsonObject {
            put("type", "user_message")
            put("id", key)
            put("ts", "2026-11-02T12:00:00Z")
            put("conversation_id", conversation.value)
            put("agent_id", agent.value)
            put("otid", clientId)
            put("content", content)
        }
        frames.emit(TransportFrameEvent(Json.decodeFromString(ServerFrameSerializer, wire.toString())))
    }

    override fun close() {
        homeLoop.close()
        scope.cancel()
    }
}
