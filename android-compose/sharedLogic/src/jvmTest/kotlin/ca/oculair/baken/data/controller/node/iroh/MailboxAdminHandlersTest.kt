package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.mailbox.AgentMailboxStore
import ca.oculair.baken.data.mailbox.storage.FileAgentMailboxStore
import ca.oculair.baken.data.mailbox.MailboxInboundMessage
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class MailboxAdminHandlersTest {
    @Test fun unauthorizedReadIsDeniedWithoutLeakingItem() = runTest {
        val router = routerWith(seed())
        val response = response(router, "mailbox.read", buildJsonObject {
            put("agentId", "recipient"); put("msgId", "m1"); put("fromAgentId", "sender")
        }, AdminRpcRequestContext.Unauthenticated)
        assertFalse(response["success"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("unauthorized", response["error"]!!.jsonPrimitive.content)
        assertTrue(response["result"] == null)
    }

    @Test fun listIsBoundedAndDoesNotLeakOtherRecipients() = runTest {
        val store = seed()
        assertTrue(store.store(message("m2", "recipient", 2)))
        assertTrue(store.store(message("m3", "other", 3)))
        val result = response(routerWith(store), "mailbox.list", buildJsonObject {
            put("agentId", "recipient"); put("folder", "inbox"); put("limit", 1)
        }, AdminRpcRequestContext(authenticated = true, authorizedAgentIds = setOf("recipient")))["result"]!!.jsonObject
        val items = result["items"]!!.jsonArray
        assertEquals(1, items.size)
        assertEquals("m2", items.single().jsonObject["msgId"]!!.jsonPrimitive.content)
    }

    @Test fun scopedAgentCannotReadOtherMailbox() = runTest {
        val response = response(routerWith(seed()), "mailbox.read", buildJsonObject {
            put("agentId", "recipient"); put("msgId", "m1"); put("fromAgentId", "sender")
        }, AdminRpcRequestContext(authenticated = true, authorizedAgentIds = setOf("other")))
        assertFalse(response["success"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(AgentScopeGuard.DENIED, response["error"]!!.jsonPrimitive.content)
    }

    @Test fun claimRejectsInScopeConversationOwnedByAnotherAgentWithoutLeakingItem() = runTest {
        val router = routerWith(seed()).also { it.conversationOwner = { "other" } }
        val response = response(router, "mailbox.claim", buildJsonObject {
            put("agentId", "recipient"); put("msgId", "m1"); put("fromAgentId", "sender")
            put("handlingConversationId", "conversation-other")
        }, AdminRpcRequestContext(
            authenticated = true,
            authorizedAgentIds = setOf("recipient", "other"),
            authorizedConversationIds = setOf("conversation-other"),
        ))
        assertFalse(response["success"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("forbidden: conversation is not owned by mailbox agent", response["error"]!!.jsonPrimitive.content)
        assertTrue(response["result"] == null)
    }

    private val claim = buildJsonObject {
        put("agentId", "recipient")
        put("msgId", "m1")
        put("fromAgentId", "sender")
        put("handlingConversationId", "conversation-a")
    }

    private fun approver() = AdminRpcRequestContext(
        authenticated = true,
        authorizedAgentIds = setOf("recipient"),
        authorizedConversationIds = setOf("conversation-a"),
        grantedCapabilities = setOf(IrohPeerCapabilities.ADMIN_FULL),
    )

    @Test
    fun claimChecksTheRecipientAgainBeforeWritingAndCanRetryAtTheHolder() = runTest {
        val router = routerWith(seed()).also { it.conversationOwner = { "recipient" } }
        val checked = mutableListOf<String>()
        val refusal = "not_holder: agent lives on other"
        router.triggerRefusal = { agent ->
            checked += agent.value
            refusal.takeIf { checked.size == 2 }
        }
        val denied = response(router, "mailbox.claim", claim, approver())
        assertEquals(refusal, denied["error"]!!.jsonPrimitive.content)
        assertEquals(listOf("recipient", "recipient"), checked)
        val other = buildJsonObject {
            claim.forEach { (key, value) -> put(key, value) }
            put("handlingConversationId", "conversation-b")
        }
        val allowed = approver().copy(authorizedConversationIds = setOf("conversation-b"))
        val accepted = response(router, "mailbox.claim", other, allowed)
        assertTrue(accepted["result"]!!.jsonObject["claimed"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun ownerChangeDuringPlacementOverridesTheCachedLookup() = runTest {
        val router = routerWith(seed()).also { it.conversationOwner = { "recipient" } }
        router.triggerRefusal = {
            router.conversationOwner = { "other" }
            "not_holder: agent lives on private-node"
        }
        val reply = response(router, "mailbox.claim", claim, approver())
        assertEquals(AgentScopeGuard.DENIED, reply["error"]!!.jsonPrimitive.content)
        assertTrue(reply["result"] == null)
    }

    @Test
    fun revocationDuringPlacementNeverReturnsTheHolderOrWritesTheClaim() = runTest {
        val router = routerWith(seed()).also { it.conversationOwner = { "recipient" } }
        val peer = approver()
        var current: AdminRpcRequestContext? = peer
        peer.refreshFromConnection = { current }
        router.triggerRefusal = {
            current = null
            "not_holder: agent lives on private-node"
        }
        val denied = response(router, "mailbox.claim", claim, peer)
        assertEquals(AgentScopeGuard.DENIED, denied["error"]!!.jsonPrimitive.content)
        assertTrue(denied["result"] == null)
    }

    private fun routerWith(store: AgentMailboxStore) = AdminRpcRouter().also { registerMailboxHandlers(it, store) }
    private fun seed(): AgentMailboxStore = FileAgentMailboxStore(tempDir()).also {
        assertTrue(it.store(message("m1", "recipient", 1)))
    }
    private fun tempDir(): File = kotlin.io.path.createTempDirectory("mailbox-rpc").toFile()
    private fun message(id: String, recipient: String, ts: Long) = MailboxInboundMessage(id, "sender", recipient, "body-$id", ts)
    private suspend fun response(
        router: AdminRpcRouter,
        method: String,
        params: kotlinx.serialization.json.JsonObject,
        context: AdminRpcRequestContext,
    ) = Json.parseToJsonElement(
        router.dispatch(AdminRpcInvocation("request", method, params, context)),
    ).jsonObject
}
