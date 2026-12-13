package com.letta.mobile.ui.mailbox

import com.letta.mobile.data.model.MessageId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.AgentId
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.mailbox.client.AdminRpcMailboxClient
import com.letta.mobile.data.mailbox.MailItem
import com.letta.mobile.data.repository.modelcontrol.AdminRpcInvoker
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class MailboxModuleTest {
    @Test
    fun rendersFoldersAndOpensAThread() = runComposeUiTest {
        setContent {
            MaterialTheme {
                MailboxModule(state("recipient", items = listOf(received("msg-1"))), MailboxModuleActions())
            }
        }
        onNodeWithTag(MailboxModuleTags.folder(MailboxFolder.Inbox)).assertIsDisplayed().assertIsSelected()
        onNodeWithTag(MailboxModuleTags.folder(MailboxFolder.Sent)).assertIsNotSelected()
        onNodeWithTag(MailboxModuleTags.item(MessageId("msg-1"))).performClick()
        onNodeWithTag(MailboxModuleTags.THREAD).assertIsDisplayed()
    }

    @Test
    fun folderNavigationSeparatesSentAndAwaiting() = runComposeUiTest {
        val sent = received("sent").copy(fromAgentId = "recipient", toAgentId = "sender")
        val awaiting = received("awaiting").copy(fromAgentId = "recipient", toAgentId = "sender", state = "awaiting")
        setContent {
            MaterialTheme {
                MailboxModule(state("recipient", listOf(sent, awaiting)), MailboxModuleActions())
            }
        }
        onNodeWithTag(MailboxModuleTags.item(MessageId("sent"))).assertDoesNotExist()
        onNodeWithTag(MailboxModuleTags.folder(MailboxFolder.Sent)).performClick()
        onNodeWithTag(MailboxModuleTags.item(MessageId("sent"))).assertIsDisplayed()
        onNodeWithTag(MailboxModuleTags.folder(MailboxFolder.Awaiting)).performClick()
        onNodeWithTag(MailboxModuleTags.item(MessageId("awaiting"))).assertIsDisplayed()
    }


    @Test
    fun awaitingOnlyShowsOutgoingMessagesWaitingForAReply() = runComposeUiTest {
        val outgoing = received("outgoing").copy(fromAgentId = "recipient", toAgentId = "sender", state = "pending")
        val incoming = received("incoming").copy(state = "pending")
        setContent {
            MaterialTheme {
                MailboxModule(state("recipient", listOf(outgoing, incoming)), MailboxModuleActions())
            }
        }
        onNodeWithTag(MailboxModuleTags.folder(MailboxFolder.Awaiting)).performClick()
        onNodeWithTag(MailboxModuleTags.item(MessageId("outgoing"))).assertIsDisplayed()
        onNodeWithTag(MailboxModuleTags.item(MessageId("incoming"))).assertDoesNotExist()
    }

    @Test
    fun threadShowsBothDirectionsButNotAnUnrelatedPairWithTheSameThreadId() = runComposeUiTest {
        val outgoing = received("outgoing").copy(
            threadId = "thread",
            fromAgentId = "recipient",
            toAgentId = "sender",
            body = "Question",
            seq = 1L,
        )
        val incoming = received("incoming").copy(threadId = "thread", body = "Answer", seq = 2L)
        val unrelated = received("unrelated").copy(
            threadId = "thread",
            fromAgentId = "recipient",
            toAgentId = "other",
            body = "Private",
            seq = 3L,
        )
        setContent {
            MaterialTheme {
                MailboxModule(
                    state("recipient", listOf(outgoing, incoming, unrelated)),
                    MailboxModuleActions(),
                )
            }
        }
        onNodeWithTag(MailboxModuleTags.folder(MailboxFolder.Sent)).performClick()
        onNodeWithTag(MailboxModuleTags.item(MessageId("outgoing"))).performClick()
        onNodeWithText("Question").assertIsDisplayed()
        onNodeWithText("Answer").assertIsDisplayed()
        onNodeWithText("Private").assertDoesNotExist()
    }

    @Test
    fun onlyAuthorizedContextLinksNavigateAndOtherAgentsAreIsolated() = runComposeUiTest {
        var opened: String? = null
        val visible = received("visible").copy(originConversationId = "allowed", handlingConversationId = "denied")
        val foreign = received("foreign").copy(toAgentId = "other")
        setContent {
            MaterialTheme {
                MailboxModule(
                    state("recipient", listOf(visible, foreign), setOf("allowed")),
                    MailboxModuleActions { opened = it },
                )
            }
        }
        onNodeWithTag(MailboxModuleTags.item(MessageId("foreign"))).assertDoesNotExist()
        onNodeWithTag(MailboxModuleTags.item(MessageId("visible"))).performClick()
        onNodeWithTag(MailboxModuleTags.context(ConversationId("allowed"))).performClick()
        onNodeWithTag(MailboxModuleTags.context(ConversationId("denied"))).assertDoesNotExist()
        assertEquals("allowed", opened)
    }

    @Test
    fun failedRefreshPreservesMailAndRetryLoadsTheNewPage() = runComposeUiTest {
        var request = 0
        val client = AdminRpcMailboxClient(AdminRpcInvoker { _, _ ->
            request++
            if (request == 1 || request == 6) error("disconnected")
            val id = if (request <= 4) "original" else "updated"
            Json.parseToJsonElement("""{"items":[${itemJson(id)}]}""")
        })
        setContent {
            MaterialTheme {
                ProvideAdminRpcMailboxModule(agentId = AgentId("recipient"), client = client) {
                    LocalMailboxModule.current?.let { MailboxModule(it, LocalMailboxModuleActions.current) }
                }
            }
        }
        waitForIdle()
        onNodeWithText("Retry mail").performClick()
        waitForIdle()
        onNodeWithText("Refresh mail").performClick()
        waitForIdle()
        onNodeWithText("original").assertIsDisplayed()
        onNodeWithText("updated").assertDoesNotExist()
        onNodeWithText("Retry mail").performClick()
        waitForIdle()
        onNodeWithText("updated").assertIsDisplayed()
    }

    @Test
    fun rpcProviderLoadsEachBoundedFolderForTheSelectedAgent() = runComposeUiTest {
        val calls = mutableListOf<Pair<String, String>>()
        val client = AdminRpcMailboxClient(AdminRpcInvoker { method, params ->
            assertEquals("mailbox.list", method)
            assertEquals("100", params["limit"].toString())
            calls += params.getValue("folder").toString().trim('"') to params.getValue("agentId").toString().trim('"')
            val folder = params["folder"]!!.toString().trim('"')
            val id = if (calls.size > 3 && folder == "inbox") "new-mail" else folder
            Json.parseToJsonElement("""{"items":[${itemJson(id)}]}""")
        })
        setContent {
            MaterialTheme {
                ProvideAdminRpcMailboxModule(agentId = AgentId("recipient"), client = client) {
                    LocalMailboxModule.current?.let { MailboxModule(it, LocalMailboxModuleActions.current) }
                }
            }
        }
        waitForIdle()
        onNodeWithTag(MailboxModuleTags.item(MessageId("inbox"))).assertIsDisplayed()
        assertEquals(3, calls.size)
        assertEquals(setOf("inbox", "sent", "awaiting"), calls.map { it.first }.toSet())
        assertEquals(setOf("recipient"), calls.map { it.second }.toSet())
        onNodeWithText("Refresh mail").performClick()
        waitForIdle()
        onNodeWithTag(MailboxModuleTags.item(MessageId("new-mail"))).assertIsDisplayed()
        assertEquals(6, calls.size)
    }

    private fun itemJson(folder: String): String = """
        {"seq":1,"msgId":"$folder","threadId":"$folder","fromAgentId":"sender",
        "toAgentId":"recipient","body":"$folder","ts":1000,"state":"delivered"}
    """.trimIndent()

    private fun state(
        agentId: String,
        items: List<MailItem>,
        authorizedContexts: Set<String> = emptySet(),
    ) = MailboxModuleState(agentId, items, authorizedContexts)

    private fun received(msgId: String) = MailItem(
        seq = 1L,
        msgId = msgId,
        threadId = msgId,
        fromAgentId = "sender",
        toAgentId = "recipient",
        body = "Please check the build",
        ts = 1000L,
        state = "delivered",
    )
}
