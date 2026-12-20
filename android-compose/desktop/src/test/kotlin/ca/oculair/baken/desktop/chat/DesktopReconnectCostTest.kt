package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcChatGateway
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.desktop.defaultDesktopBootstrapState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * letta-mobile-ca0qw: the desktop's reconnects cost O(1) `conversation.list`, never O(roster). The host measured
 * ~140 (Windows) and ~178 (Linux) `conversation.list` per desktop connection against ~1.5 for the Android app,
 * which reads through the shared bounded listing (letta-mobile-fj56l). This drives the desktop's own composition
 * ([DesktopChatController] over the [IrohAdminRpcChatGateway] that `DesktopIrohBindings` builds) against a host
 * that answers `conversation.list` as `ConversationAdminHandlers` does, and counts its per-agent reads.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopReconnectCostTest {
    private companion object {
        /** Visible agents on the prod host when the reconnect bursts were measured. */
        const val ROSTER_SIZE = 136
        const val RECONNECTS = 5
        const val RECENTS_DEFAULT = 30

        /** The host's refusal of visible recents (`ConversationAdminHandlers.visibleRecents`, no visibility index). */
        val REFUSED_NO_INDEX = refusal("capability_unavailable: visible_only requires local agent visibility")
        val REFUSED_NOT_FOUND = refusal("conversation not found")
        val REFUSED_METHOD = refusal("capability_unavailable: unexpected method")

        fun refusal(error: String) = AppServerInboundFrame.AdminRpcResponse("request", success = false, error = error)

        fun stamp(n: Int): String = "2026-11-14T${(n / 60).toString().padStart(2, '0')}:${(n % 60).toString().padStart(2, '0')}:00Z"
    }

    private val roster = List(ROSTER_SIZE) { Agent(AgentId("agent-$it"), name = "Agent $it") }

    private fun TestScope.desktop(host: Host): DesktopChatController = DesktopChatController(
        bootstrapState = defaultDesktopBootstrapState(),
        scope = backgroundScope,
        gatewayFactory = { IrohAdminRpcChatGateway(host, deviceLabel = "desktop-reconnect-cost") },
        rosterProvider = { roster },
        conversationChanges = host,
    )

    private fun TestScope.reconnect(host: Host) {
        host.state.value = ChannelTransportState.Disconnected(1006, "offline")
        runCurrent()
        host.state.value = ChannelTransportState.Connected("server", "session", "device")
        runCurrent()
    }

    @Test
    fun aDesktopOpensAndReconnectsOnAHealthyHostReadingOnlyRecents() = runTest {
        val host = Host()
        val controller = desktop(host)
        controller.start()
        runCurrent()
        val opened = host.counts()
        host.reset()

        repeat(RECONNECTS) { reconnect(host) }
        val reconnected = host.counts()
        println("desktop open=$opened reconnects($RECONNECTS)=$reconnected roster=$ROSTER_SIZE")

        assertEquals(Counts(recents = 1, agentLists = 0), opened, "the open reads one recents page; per-agent reads: ${opened.agentLists}")
        assertEquals(
            Counts(recents = RECONNECTS, agentLists = 0), reconnected,
            "admin calls for $RECONNECTS desktop reconnects of a $ROSTER_SIZE-agent roster",
        )
        assertEquals(RECENTS_DEFAULT, controller.state.value.conversations.size, "the desktop lists the recents page")
        controller.close()
    }

    @Test
    fun aFocusedAgentIsTheOnlyAgentTheDesktopLists() = runTest {
        val host = Host()
        val controller = desktop(host)
        controller.start()
        runCurrent()
        host.reset()

        controller.focusAgent("agent-100")
        runCurrent()
        reconnect(host)

        assertEquals(listOf("agent-100"), host.agentLists, "focus reads its agent once; a reconnect reads none")
        assertTrue(controller.state.value.conversations.any { it.id == "conv-100" }, "the focused agent's chat is listed")
        controller.close()
    }

    @Test
    fun aDesktopOnAHostWithoutRecentsNeverSweepsTheRosterOnReconnect() = runTest {
        val host = Host(visibilityIndex = false)
        val controller = desktop(host)
        controller.start()
        runCurrent()
        assertEquals(ROSTER_SIZE, host.agentLists.size, "the explicit open of a legacy host reads each visible agent once")
        host.reset()

        repeat(RECONNECTS) { reconnect(host) }

        assertEquals(
            Counts(recents = RECONNECTS, agentLists = 0), host.counts(),
            "a legacy host's reconnects only probe for recents again; per-agent reads: ${host.agentLists.size}",
        )
        assertEquals(ROSTER_SIZE, controller.state.value.conversations.size, "a reconnect never empties the list")
        controller.close()
    }

    private data class Counts(val recents: Int, val agentLists: Int)

    /** The host's `conversation.list` / `conversation.get`, counting every list and refusing what the real one refuses. */
    private class Host(private val visibilityIndex: Boolean = true) : NoOpChannelTransport() {
        override val events = MutableSharedFlow<ServerFrame>(extraBufferCapacity = 32)
        override val state = MutableStateFlow<ChannelTransportState>(ChannelTransportState.Connected("server", "session", "device"))
        private var recents = 0
        val agentLists = mutableListOf<String>()

        private val rows = List(ROSTER_SIZE) { index ->
            buildJsonObject {
                put("id", "conv-$index")
                put("agent_id", "agent-$index")
                put("summary", "Chat $index")
                put("archived", false)
                put("last_message_at", stamp(ROSTER_SIZE - index))
                put("updated_at", stamp(ROSTER_SIZE - index))
            }
        }

        fun reset() {
            recents = 0
            agentLists.clear()
        }

        fun counts() = Counts(recents, agentLists.size)

        override suspend fun adminRpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse {
            val request = Request(body?.let { LettaJson.wire.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap()))
            return when (method) {
                "conversation.list" -> list(request)
                "conversation.get" -> rows.firstOrNull { Request(it).id == path.substringAfterLast('/') }?.let(::answer)
                    ?: REFUSED_NOT_FOUND
                else -> REFUSED_METHOD
            }
        }

        private fun list(request: Request): AppServerInboundFrame.AdminRpcResponse {
            val agent = request.agent ?: return listRecents(request)
            agentLists += agent
            val own = rows.filter { Request(it).agent == agent }
            return answer(JsonArray(own.take(request.limit ?: own.size)))
        }

        /** Visible recents (`visible_only`); a list with neither an agent nor the opt-in is never asked for. */
        private fun listRecents(request: Request): AppServerInboundFrame.AdminRpcResponse {
            check(request.visibleOnly) { "the desktop never lists every agent at once" }
            recents++
            if (!visibilityIndex) return REFUSED_NO_INDEX
            return answer(JsonArray(rows.take(request.limit ?: RECENTS_DEFAULT)))
        }

        private fun answer(result: JsonElement) = AppServerInboundFrame.AdminRpcResponse("request", success = true, result = result)
    }

    /** The `conversation.list` params (or a row) the fake host reads. */
    private class Request(private val params: JsonObject) {
        val id: String? get() = (params["id"] as? JsonPrimitive)?.contentOrNull
        val agent: String? get() = (params["agent_id"] as? JsonPrimitive)?.contentOrNull
        val limit: Int? get() = (params["limit"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        val visibleOnly: Boolean get() = (params["visible_only"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
    }
}
