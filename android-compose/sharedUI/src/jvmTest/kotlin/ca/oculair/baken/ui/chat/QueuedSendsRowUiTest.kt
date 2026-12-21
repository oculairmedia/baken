@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.chat.send.ConversationSendQueue
import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.chat.send.QueuedChatSend
import ca.oculair.baken.data.chat.send.QueuedSendId
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The queued-message row: "1 message queued" with the next message's first line and three labelled
 * buttons for it (send now, edit, remove); with more waiting, a "+N" that opens the rest with the same
 * buttons; Edit disabled where the host cannot take a message back.
 */
class QueuedSendsRowUiTest {
    private val cancelled = mutableListOf<String>()
    private val sentNow = mutableListOf<String>()
    private val edited = mutableListOf<String>()

    private fun send(id: String, text: String) =
        QueuedChatSend(id = QueuedSendId(id), conversationId = QueueConversationId("conv-1"), text = text)

    private fun ComposeUiTest.show(queue: ConversationSendQueue, editable: Boolean = true) = setContent {
        MaterialTheme {
            QueuedSendsPanel(
                queue = queue,
                actions = QueuedSendActions(
                    onCancel = { cancelled += it.value },
                    onSendNow = { sentNow += it.value },
                    onEdit = if (editable) ({ item -> edited += item.id.value }) else null,
                ),
            )
        }
    }

    private val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    @Test
    fun oneQueuedMessageIsOneRowWithItsThreeButtons() = runComposeUiTest {
        show(ConversationSendQueue(items = listOf(send("a", "Check the nightly build\nand then the tests"))))
        onNodeWithText("1 message queued").assertExists()
        // The first line only, dimmed beside the count.
        onNodeWithText("Check the nightly build").assertExists()
        onNodeWithTag(QueuedSendsPanelTestTags.MORE).assertDoesNotExist()

        onNodeWithTag(QueuedSendsPanelTestTags.SEND_NOW + "a")
            .assertContentDescriptionEquals("Send queued message now")
            .assert(button)
            .performClick()
        onNodeWithTag(QueuedSendsPanelTestTags.EDIT + "a").assertContentDescriptionEquals("Edit queued message").performClick()
        onNodeWithTag(QueuedSendsPanelTestTags.CANCEL + "a").assertContentDescriptionEquals("Remove queued message").performClick()
        waitForIdle()
        assertEquals(listOf("a"), sentNow)
        assertEquals(listOf("a"), edited)
        assertEquals(listOf("a"), cancelled)
    }

    @Test
    fun refusedMoveKeepsItsTargetAndControlsAboveTheWaitingMessage() = runComposeUiTest {
        val target = ca.oculair.baken.data.chat.send.kinds.QueuedKind.Move("laptop", "Laptop") { null }
        val move = send("move", "").copy(kind = target, failure = "Missing profile")
        show(ConversationSendQueue(items = listOf(move, send("b", "after")), paused = true))
        onNodeWithText("Missing profile").assertExists()
        onNodeWithText("Run on Laptop").assertExists()
        onNodeWithTag(QueuedSendsPanelTestTags.SEND_NOW + "move").assertContentDescriptionEquals("Send queued move now").performClick()
        onNodeWithTag(QueuedSendsPanelTestTags.EDIT + "move").assertContentDescriptionEquals("Edit queued move").performClick()
        onNodeWithTag(QueuedSendsPanelTestTags.CANCEL + "move").assertContentDescriptionEquals("Remove queued move").performClick()
        waitForIdle()
        assertEquals(listOf("move"), sentNow)
        assertEquals(listOf("move"), edited)
        assertEquals(listOf("move"), cancelled)
        checkBlockedRow()
    }

    @Test
    fun executingMoveBlocksOnlySendNowOnLaterRows() = runComposeUiTest {
        val target = ca.oculair.baken.data.chat.send.kinds.QueuedKind.Move("laptop", "Laptop") { null }
        val move = send("move", "").copy(kind = target, executing = true)
        show(ConversationSendQueue(items = listOf(move, send("b", "after"))))
        checkBlockedRow()
    }

    private fun ComposeUiTest.checkBlockedRow() {
        onNodeWithTag(QueuedSendsPanelTestTags.MORE).performClick()
        onNodeWithTag(QueuedSendsPanelTestTags.SEND_NOW + "b").assertIsNotEnabled()
        onNodeWithTag(QueuedSendsPanelTestTags.EDIT + "b").performClick()
        onNodeWithTag(QueuedSendsPanelTestTags.CANCEL + "b").performClick()
        assertEquals("b", edited.last())
        assertEquals("b", cancelled.last())
    }

    @Test
    fun threeQueuedOpenTheRestUnderTheRowWithTheSameButtons() = runComposeUiTest {
        show(ConversationSendQueue(items = listOf(send("a", "first"), send("b", "second"), send("c", "third"))))
        onNodeWithText("3 messages queued").assertExists()
        onNodeWithText("second").assertDoesNotExist()
        onNodeWithTag(QueuedSendsPanelTestTags.MORE)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"))
            .performClick()
        waitForIdle()
        onNodeWithTag(QueuedSendsPanelTestTags.MORE)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
        onNodeWithText("Queued · 2").assertExists()
        onNodeWithText("third").assertExists()
        onNodeWithTag(QueuedSendsPanelTestTags.SEND_NOW + "c").performClick()
        onNodeWithTag(QueuedSendsPanelTestTags.EDIT + "b").performClick()
        onNodeWithTag(QueuedSendsPanelTestTags.CANCEL + "b").performClick()
        waitForIdle()
        assertEquals(listOf("c"), sentNow)
        assertEquals(listOf("b"), edited)
        assertEquals(listOf("b"), cancelled)
    }

    @Test
    fun editIsDisabledWhereTheHostCannotTakeAMessageBack() = runComposeUiTest {
        show(ConversationSendQueue(items = listOf(send("a", "first"))), editable = false)
        onNodeWithTag(QueuedSendsPanelTestTags.EDIT + "a").assertIsNotEnabled()
    }
}
