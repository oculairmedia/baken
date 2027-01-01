package ca.oculair.baken.data.repository

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.testutil.FakeChannelTransport
import ca.oculair.baken.testutil.FakeSettingsRepository
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * letta-mobile-qfa81 (P4 rows 3-6): client wiring for conversation B-tier
 * reads/writes over admin_rpc. Verifies method/path shape and result decoding.
 */
class IrohAdminRpcConversationSourceTest {
    private fun source(transport: FakeChannelTransport): IrohAdminRpcConversationListSource {
        val settings = FakeSettingsRepository(
            initialActiveConfig = LettaConfig(
                id = "iroh",
                mode = LettaConfig.Mode.SELF_HOSTED,
                serverUrl = "iroh://EndpointTicket",
            ),
        )
        return IrohAdminRpcConversationListSource(transport, settings)
    }

    private fun ok(result: String) = AppServerInboundFrame.AdminRpcResponse(
        requestId = "req",
        success = true,
        result = Json.parseToJsonElement(result),
    )

    @Test
    fun `getConversation routes to conversation_get and decodes`() = runTest {
        val transport = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ -> ok("""{"id":"conv-1","agent_id":"agent-1","summary":"hi"}""") }
        }
        val conv = source(transport).getConversation(ConversationId("conv-1"))

        val call = transport.adminRpcCalls.single()
        assertEquals("conversation.get", call.method)
        assertEquals("/v1/conversations/conv-1", call.path)
        assertEquals("conv-1", conv.id.value)
        assertEquals("hi", conv.summary)
    }

    @Test
    fun `createConversation routes to conversation_create with agent id in body`() = runTest {
        val transport = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ -> ok("""{"id":"conv-2","agent_id":"agent-1"}""") }
        }
        val conv = source(transport).createConversation(AgentId("agent-1"), summary = "new")

        val call = transport.adminRpcCalls.single()
        assertEquals("conversation.create", call.method)
        assertEquals("/v1/conversations", call.path)
        assertTrue(call.body.orEmpty().contains("\"agent_id\":\"agent-1\""))
        assertTrue(call.body.orEmpty().contains("\"summary\":\"new\""))
        assertEquals("conv-2", conv.id.value)
    }

    @Test
    fun `updateConversation routes to conversation_update with summary body and decodes`() = runTest {
        val transport = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ -> ok("""{"id":"conv-1","agent_id":"agent-1","summary":"renamed"}""") }
        }

        val conv = source(transport).updateConversation(ConversationId("conv-1"), "renamed")

        val call = transport.adminRpcCalls.single()
        assertEquals("conversation.update", call.method)
        assertEquals("/v1/conversations/conv-1", call.path)
        assertEquals("""{"summary":"renamed"}""", call.body)
        assertEquals("renamed", conv.summary)
    }

    @Test
    fun `updateConversation fails when result is missing`() = runTest {
        val transport = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ -> AppServerInboundFrame.AdminRpcResponse("req", success = true) }
        }

        val thrown = runCatching {
            source(transport).updateConversation(ConversationId("conv-1"), "renamed")
        }.exceptionOrNull()

        assertTrue(thrown!!.message.orEmpty().contains("returned no result"))
    }

    @Test
    fun `deleteConversation archives because conversation_delete is unavailable`() = runTest {
        val transport = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ -> ok("""{"id":"conv-1","agent_id":"a","archived":true}""") }
        }
        source(transport).deleteConversation(ConversationId("conv-1"))

        val call = transport.adminRpcCalls.single()
        assertEquals("conversation.archive", call.method)
        assertEquals("/v1/conversations/conv-1", call.path)
    }

    @Test
    fun `setConversationArchived routes archive and restore to distinct methods`() = runTest {
        val archived = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ -> ok("""{"id":"c","agent_id":"a","archived":true}""") }
        }
        source(archived).setConversationArchived(ConversationId("c"), archived = true)
        assertEquals("conversation.archive", archived.adminRpcCalls.single().method)
        assertEquals("/v1/conversations/c", archived.adminRpcCalls.single().path)

        val restored = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ -> ok("""{"id":"c","agent_id":"a","archived":false}""") }
        }
        source(restored).setConversationArchived(ConversationId("c"), archived = false)
        assertEquals("conversation.restore", restored.adminRpcCalls.single().method)
        assertEquals("/v1/conversations/c", restored.adminRpcCalls.single().path)
    }

    /**
     * The App Server's own list rule (letta.js `listLocalConversations`): newest first, rows behind `after`,
     * and 20 rows when the request names no limit. Archived chats are in the list.
     */
    private fun listingHost(chats: Int, ignoresCursor: Boolean = false) = FakeChannelTransport().apply {
        adminRpcHandler = { _, _, body ->
            val params = Json.parseToJsonElement(body.orEmpty()).jsonObject
            val after = params["after"]?.jsonPrimitive?.content.takeUnless { ignoresCursor }
            val first = after?.removePrefix("c")?.toInt()?.plus(1) ?: 1
            val limit = params["limit"]?.jsonPrimitive?.int ?: 20
            ok((first..chats).take(limit).joinToString(",", "[", "]") { n ->
                """{"id":"c$n","agent_id":"${params.getValue("agent_id").jsonPrimitive.content}","archived":${n == chats}}"""
            })
        }
    }

    @Test
    fun `an agent's list has every chat, the oldest archived one too`() = runTest {
        val transport = listingHost(chats = 120)
        val rows = source(transport).listConversations(AgentId("agent-1"))

        assertEquals((1..120).map { "c$it" }, rows.map { it.id.value })
        assertEquals(listOf("c120"), rows.filter { it.archived == true }.map { it.id.value })
        assertEquals("three pages for 120 chats", 3, transport.adminRpcCalls.size)
    }

    @Test
    fun `a short list costs one request`() = runTest {
        val transport = listingHost(chats = 7)
        assertEquals(7, source(transport).listConversations(AgentId("agent-1")).size)
        assertEquals(1, transport.adminRpcCalls.size)
    }

    @Test
    fun `a host that ignores the cursor cannot keep the list reading`() = runTest {
        val transport = listingHost(chats = 120, ignoresCursor = true)
        assertEquals(50, source(transport).listConversations(AgentId("agent-1")).size)
        assertEquals(2, transport.adminRpcCalls.size)
    }

    @Test
    fun `a failed page fails the list instead of storing half of it`() = runTest {
        val transport = listingHost(chats = 120)
        val answer = checkNotNull(transport.adminRpcHandler)
        transport.adminRpcHandler = { method, path, body ->
            if ("after" in body.orEmpty()) AppServerInboundFrame.AdminRpcResponse("req", success = false, error = "boom")
            else answer(method, path, body)
        }
        assertTrue(runCatching { source(transport).listConversations(AgentId("agent-1")) }.isFailure)
    }

    @Test
    fun `failure envelope surfaces as error`() = runTest {
        val transport = FakeChannelTransport().apply {
            adminRpcHandler = { _, _, _ ->
                AppServerInboundFrame.AdminRpcResponse("req", success = false, error = "boom")
            }
        }
        val thrown = runCatching { source(transport).getConversation(ConversationId("conv-1")) }.exceptionOrNull()
        assertTrue(thrown!!.message.orEmpty().contains("boom"))
    }
}
