package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.voice.InMemoryVoiceSetupPersistence
import ca.oculair.baken.data.controller.node.iroh.voice.StoredVoiceSetup
import ca.oculair.baken.data.controller.node.iroh.voice.VoiceGrantsReader
import ca.oculair.baken.data.controller.node.iroh.voice.VoiceSetupState
import ca.oculair.baken.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.voice.host.HostVoiceGrants
import ca.oculair.baken.data.voice.host.v2.HostVoiceV2Settings
import ca.oculair.baken.data.voice.host.v2.base.VoiceSettingsRevision
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import ca.oculair.baken.data.voice.host.v2.base.VoiceTurnId
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertTrue

/** What a live start asks the App Server for, with no environment set: the route is exercised, only the relay is not. */
class LiveRoutesDefaultTest {
    private class Server : AppServerClient {
        override val events = MutableSharedFlow<AppServerReceivedFrame>(replay = 1)
        val asked = mutableListOf<String>()
        override suspend fun agentRetrieve(command: AppServerCommand.AgentRetrieve): AppServerInboundFrame.AgentRetrieveResponse {
            asked += "agent_retrieve"
            return AppServerInboundFrame.AgentRetrieveResponse(
                command.requestId, true, buildJsonObject { put("id", command.agentId); put("name", "Lester") },
            )
        }
        override suspend fun conversationRetrieve(
            command: AppServerCommand.ConversationRetrieve,
        ): AppServerInboundFrame.ConversationRetrieveResponse {
            asked += "conversation_retrieve"
            return AppServerInboundFrame.ConversationRetrieveResponse(
                command.requestId, true, buildJsonObject { put("id", command.conversationId); put("agent_id", "agent") },
            )
        }
        override suspend fun conversationMessagesList(
            command: AppServerCommand.ConversationMessagesList,
        ): AppServerInboundFrame.ConversationMessagesListResponse {
            asked += "conversation_messages_list"
            return AppServerInboundFrame.ConversationMessagesListResponse(command.requestId, true, JsonArray(emptyList()))
        }
        override suspend fun conversationList(
            command: AppServerCommand.ConversationList,
        ): AppServerInboundFrame.ConversationListResponse {
            asked += "conversation_list"
            val dedicated = buildJsonObject {
                put("id", "voice-chat"); put("agent_id", "agent")
                put("tags", JsonArray(listOf(JsonPrimitive(AppServerVoiceConversations.DEDICATED_TAG))))
            }
            return AppServerInboundFrame.ConversationListResponse(command.requestId, true, JsonArray(listOf(dedicated)))
        }
        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) = error("unused")
        override suspend fun input(command: AppServerCommand.Input): Unit = error("unused")
        override suspend fun sync(command: AppServerCommand.Sync) = error("unused")
        override suspend fun abort(command: AppServerCommand.AbortMessage) = error("unused")
        override suspend fun adminRpc(command: AppServerCommand.AdminRpc) = error("unused")
        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse): Unit = error("unused")
    }

    private val readAndSend = setOf(IrohPeerCapabilities.CHAT_READ, IrohPeerCapabilities.CHAT_SEND)

    private suspend fun TestScope.liveStart(
        capabilities: Set<String>,
        seeded: Boolean = false,
        focused: Boolean = true,
    ): List<String> {
        val server = Server()
        val devices = ActiveVoiceDevices().also { it.select("peer", false) }
        val router = AdminRpcRouter()
        val grants = VoiceGrantsReader(
            InMemoryVoiceSetupPersistence(
                VoiceSetupState(setup = StoredVoiceSetup("https://speech.example", grants = HostVoiceGrants(audioForTranscription = true))),
            ),
        )
        VoiceLiveRoutes("ws://localhost:1234", backgroundScope).register(
            router, devices, AtomicBoolean(), VoiceLiveAppServer(AppServerVoiceConversations(server)),
            liveSeed = { _: String, _: VoiceTurnId ->
                if (seeded) Triple(AgentId("agent"), ConversationId("chat"), "seed words") else null
            },
            settings = { HostVoiceV2Settings(revision = VoiceSettingsRevision("initial")) },
            grants = grants,
        )
        val context = AdminRpcRequestContext(
            authenticated = true, authenticatedEndpointId = "peer", pairedDevice = true,
            authorizedAgentIds = setOf("agent"), grantedCapabilities = capabilities,
        )
        context.refreshFromConnection = { context }
        val params = buildJsonObject {
            putJsonObject("target") {
                put("agent_id", "agent")
                if (focused) putJsonObject("focus") { put("agent_id", "agent"); put("conversation_id", "chat") }
            }
            if (seeded) put("turn_id", "voice-turn")
        }
        val response = router.dispatch(AdminRpcInvocation("start", HostVoiceV2Wire.LIVE_START, params, context))
        assertTrue(response.contains("\"success\":true"), response)
        runCurrent() // never advanceUntilIdle: an unattached call ends after ten virtual seconds
        return server.asked
    }

    @Test fun contextIsAlwaysPreparedWithNoSettingToTurnItOff() = runTest {
        val asked = liveStart(readAndSend)
        assertTrue("conversation_messages_list" in asked, "the focused chat is read by default: $asked")
        assertTrue("agent_retrieve" in asked, "the agent's name is read by default: $asked")
    }

    /** A call opened by a wake phrase has no chat on screen: it goes to the agent's voice conversation and remembers it. */
    @Test fun aCallWithNoFocusedChatReadsTheVoiceConversation() = runTest {
        val asked = liveStart(readAndSend, focused = false)
        assertTrue("conversation_list" in asked, "the voice conversation is looked up: $asked")
        assertTrue("conversation_messages_list" in asked, "and its earlier calls are read: $asked")
    }

    @Test fun aCallWithNoFocusedChatStillNeedsChatRead() = runTest {
        val asked = liveStart(setOf(IrohPeerCapabilities.CHAT_SEND), focused = false)
        assertTrue("conversation_messages_list" !in asked, "$asked")
    }

    @Test fun peerWithoutChatReadGetsIdentityButNoTranscript() = runTest {
        val asked = liveStart(setOf(IrohPeerCapabilities.CHAT_SEND))
        assertTrue("conversation_messages_list" !in asked, "$asked")
        assertTrue("agent_retrieve" in asked, "$asked")
    }

    @Test fun seededCallStillLearnsWhoItIsAndStillReadsTheChat() = runTest {
        val asked = liveStart(readAndSend, seeded = true)
        assertTrue("agent_retrieve" in asked, "$asked")
        assertTrue("conversation_messages_list" in asked, "a seeded call carries the summary context too: $asked")
    }

    @Test fun seededCallWithoutChatReadStillGetsIdentityButNoTranscript() = runTest {
        val asked = liveStart(setOf(IrohPeerCapabilities.CHAT_SEND), seeded = true)
        assertTrue("conversation_messages_list" !in asked, "$asked")
        assertTrue("agent_retrieve" in asked, "$asked")
    }

    /** There is no environment switch for the chat handoff: the source never reads one. */
    @Test fun noEnvironmentSwitchGuardsTheHandoff() {
        val root = generateSequence(java.io.File(System.getProperty("user.dir"))) { it.parentFile }
            .first { java.io.File(it, "android-compose/sharedLogic/src/jvmAndAndroid").isDirectory }
        val voice = java.io.File(
            root, "android-compose/sharedLogic/src/jvmAndAndroid/kotlin/ca/oculair/baken/data/controller/node/iroh/voice",
        )
        val switch = "BAKEN_LIVE" + "_CONTEXT\""
        val readers = voice.walkTopDown().filter { it.extension == "kt" && it.readText().contains(switch) }.toList()
        assertTrue(readers.isEmpty(), "still reads the removed switch: $readers")
    }
}
