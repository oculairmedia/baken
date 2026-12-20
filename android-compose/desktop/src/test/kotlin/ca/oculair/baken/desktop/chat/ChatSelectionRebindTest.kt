package ca.oculair.baken.desktop.chat

import ca.oculair.baken.desktop.defaultDesktopBootstrapState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSelectionRebindTest {
    @Test
    fun reselectingSameListedConversationRefreshesOnlyStaleBindingAndKeepsDraft() = runTest {
        val gateway = FakeDesktopChatGateway(conversationIds = listOf("conv-1", "conv-2"))
        val controller = DesktopChatController(
            bootstrapState = defaultDesktopBootstrapState(), scope = this,
            rosterProvider = TEST_ROSTER, gatewayFactory = { gateway },
        )
        try {
            controller.start()
            runCurrent()
            var current = true
            controller.selectConversation("conv-1") { current }
            runCurrent()
            controller.updateComposerText("draft")
            val before = controller.state.value
            assertNull(controller.selectConversation("conv-1") { current })
            current = false
            assertNotNull(controller.selectConversation("conv-1"))
            runCurrent()
            assertEquals(before.selectionGeneration + 1, controller.state.value.selectionGeneration)
            assertEquals(before.composer, controller.state.value.composer)
            assertNull(controller.selectConversation("not-listed"))
            assertEquals(before.composer, controller.state.value.composer)
            controller.selectConversation("conv-2")
            runCurrent()
            assertEquals("", controller.state.value.composerText)
        } finally {
            controller.close()
        }
    }
}
