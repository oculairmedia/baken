package com.letta.mobile.cli.commands

import com.letta.mobile.data.controller.extras.ExternalToolRegistry
import com.letta.mobile.data.controller.extras.ExternalToolResult
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.controller.extras.ExternalToolCaller
import com.letta.mobile.data.controller.node.iroh.LocalBackendLayout
import com.letta.mobile.data.meridian.endpoint.MeridianCallerBinder
import com.letta.mobile.data.meridian.endpoint.MeridianCallerBindingMode
import com.letta.mobile.data.meridian.endpoint.MeridianLiveCalls
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.Conversation
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.transport.appserver.AppServerChannel
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerInputPayload
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConversationNoteRegistrationTest {
    private val client = Proxy.newProxyInstance(
        AppServerClient::class.java.classLoader, arrayOf(AppServerClient::class.java),
    ) { _, method, _ -> error("No App Server call allowed for unverified callers: ${method.name}") } as AppServerClient

    @Test
    fun `registration shares tools with the registry and unverified calls never reach the client`() = runBlocking {
        val directory = Files.createTempDirectory("conversation-note-registration").toFile()
        try {
            val registry = ExternalToolRegistry.hostTools(emptyList())
            registerConversationNoteTools(registry, client, directory)
            assertEquals(setOf("conversation_note_send", "conversation_list_own"), registry.invocableTools().map { it.name }.toSet())
            val result = registry.invoke("conversation_list_own", JsonObject(emptyMap()), "agent-note-owner", "local-conv-note-source")
            val receipt = Json.parseToJsonElement((result as ExternalToolResult.Success).content).jsonObject
            assertEquals("unverified_caller", receipt["reason"]?.jsonPrimitive?.content)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `live-call binding and real metadata reach the explicit target with a host header`() = runBlocking {
        val directory = Files.createTempDirectory("conversation-note-metadata").toFile()
        val agent = AgentId("agent-note-owner")
        val source = Conversation(ConversationId("local-conv-note-source"), agent, tags = listOf("lane:inbox"))
        val target = Conversation(ConversationId("local-conv-note-target"), agent)
        val inputs = mutableListOf<AppServerCommand.Input>()
        val acceptingClient = Proxy.newProxyInstance(
            AppServerClient::class.java.classLoader, arrayOf(AppServerClient::class.java),
        ) { _, method, args ->
            check(method.name == "inputAwaitingAcceptance")
            val command = args[0] as AppServerCommand.Input
            inputs += command
            AppServerInboundFrame.InputAccepted(requireNotNull(command.requestId), command.runtime, true, "queued")
        } as AppServerClient
        try {
            writeConversation(directory, source)
            writeConversation(directory, target)
            val registry = ExternalToolRegistry.hostTools(emptyList())
            registerConversationNoteTools(registry, acceptingClient, directory)
            val caller = liveCaller(source)
            val receipt = registry.invoke("conversation_note_send", buildJsonObject {
                put("to_conversation", target.id.value)
                put("body", "handoff")
            }, caller) as ExternalToolResult.Success
            assertEquals("accepted", Json.parseToJsonElement(receipt.content).jsonObject["status"]?.jsonPrimitive?.content)
            assertEquals(target.id.value, inputs.single().runtime.conversationId)
            val message = (inputs.single().payload as AppServerInputPayload.CreateMessage).messages.single()
            assertTrue(message.content.jsonPrimitive.content.startsWith("[Conversation note from ${source.id.value}; lane:inbox]"))
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun writeConversation(directory: File, conversation: Conversation) {
        val path = LocalBackendLayout.conversationDir(directory, conversation.id, conversation.agentId)
        path.mkdirs()
        File(path, LocalBackendLayout.CONVERSATION_FILE).writeText(Json.encodeToString(Conversation.serializer(), conversation))
    }

    private suspend fun liveCaller(source: Conversation): ExternalToolCaller {
        val calls = MeridianLiveCalls({ 0L }, { "test-token" })
        val scope = AppServerRuntimeScope(agentId = source.agentId.value, conversationId = source.id.value)
        val delta = buildJsonObject {
            put("message_type", "client_tool_start")
            put("tool_name", "Bash")
            put("tool_call_id", "note-shell-call")
            put("tool_args", buildJsonObject { put("command", "meridian tool conversation_note_send") })
        }
        calls.observe(AppServerReceivedFrame(
            AppServerChannel.Stream,
            AppServerInboundFrame.StreamDelta(scope, 1L, "2026-11-15T00:00:00Z", "note-start", delta),
            JsonObject(emptyMap()),
        ))
        val binder = MeridianCallerBinder(MeridianCallerBindingMode.LIVE_CALL, calls)
        return binder.bind(binder.issue("note-shell-call").getOrThrow(), null, null).getOrThrow()
    }

    @Test
    fun `missing backend leaves the tools unavailable`() {
        val registry = ExternalToolRegistry.hostTools(emptyList())
        registerConversationNoteTools(registry, client, null)
        assertTrue(registry.invocableTools().isEmpty())
    }
}
