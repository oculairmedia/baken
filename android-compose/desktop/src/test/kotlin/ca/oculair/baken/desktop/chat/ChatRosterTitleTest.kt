package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.chat.runtime.ConversationSummaryGateway
import ca.oculair.baken.data.chat.runtime.ConversationSummaryUpdate
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.desktop.defaultDesktopBootstrapState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRosterTitleTest {
    @Test
    fun rollbackRestoresOnlyTheTitleTheFailedRequestWrote() = runTest {
        val release = CompletableDeferred<Unit>()
        val gateway = object : FakeDesktopChatGateway(), ConversationSummaryGateway {
            override suspend fun setConversationSummary(update: ConversationSummaryUpdate): Conversation {
                if (update.summary.value == "Delayed") release.await()
                if (update.summary.value != "Final") error("rejected")
                return getConversation(update.conversationId.value).copy(summary = update.summary.value)
            }
        }
        val controller = DesktopChatController(
            bootstrapState = defaultDesktopBootstrapState(), scope = this,
            rosterProvider = TEST_ROSTER, gatewayFactory = { gateway },
        )
        try {
            controller.start()
            runCurrent()
            val conversation = ConversationId("conv-1")
            val original = controller.state.value.conversations.single().title
            controller.conversationManagement.persistTitle(conversation, "Rejected")
            assertEquals("Rejected", controller.state.value.conversations.single().title)
            runCurrent()
            assertEquals(original, controller.state.value.conversations.single().title)
            controller.conversationManagement.persistTitle(conversation, "Delayed")
            runCurrent()
            controller.conversationManagement.persistTitle(conversation, "Final")
            runCurrent()
            release.complete(Unit)
            runCurrent()
            assertEquals("Final", controller.state.value.conversations.single().title)
        } finally {
            release.complete(Unit)
            controller.close()
        }
    }
}
