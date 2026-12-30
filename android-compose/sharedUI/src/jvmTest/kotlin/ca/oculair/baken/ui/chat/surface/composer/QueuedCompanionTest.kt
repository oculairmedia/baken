@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.chat.send.ConversationSendQueue
import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.chat.send.QueuedChatSend
import ca.oculair.baken.data.chat.send.QueuedSendId
import ca.oculair.baken.ui.chat.surface.timeline.ChatTimelineTags
import ca.oculair.baken.ui.mascot.FakeMascotShell
import ca.oculair.baken.ui.mascot.MascotStage
import ca.oculair.baken.ui.mascot.MascotTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class QueuedCompanionTest {
    private val next = QueuedChatSend(QueuedSendId("next"), QueueConversationId("conv-1"), "Continue")
    private val waiting = ConversationSendQueue(items = listOf(next))

    @Test
    fun queuedTurnKeepsSeatAndViewportAcrossIdleGap() = runComposeUiTest {
        val port = CompanionTestPort()
        val active = port.uiState.value.copy(sendQueue = waiting, isStreaming = true)
        port.uiState.value = active
        val shell = FakeMascotShell(COMPANION_TEST_AGENT)
        setTouchCompanionContent(port, shell)
        mainClock.advanceTimeBy(COMPANION_TEST_SETTLE_MILLIS)
        val key = MascotTransport.SeatKey(COMPANION_TEST_AGENT, MascotStage.COMPOSER_COMPANION)
        fun viewport() = onNodeWithTag(ChatTimelineTags.LIST).fetchSemanticsNode().boundsInRoot
        val area = viewport()
        val seat = assertNotNull(shell.transport.seat(key)?.bounds)
        assertTrue(seat.width > 0f)
        fun checkLayout() {
            assertEquals(area, viewport())
            assertEquals(seat, shell.transport.seat(key)?.bounds)
        }
        runOnIdle { port.uiState.value = active.copy(isStreaming = false, isAgentTyping = false) }
        repeat(5) {
            mainClock.advanceTimeByFrame()
            checkLayout()
        }
        mainClock.advanceTimeBy(10L, ignoreFrameDuration = true)
        runOnIdle { port.uiState.value = active }
        mainClock.advanceTimeBy(96L)
        checkLayout()
    }

    @Test
    fun onlyRunnableHeadKeepsIdleCompanionWorking() {
        val idle = CompanionTestPort(typing = false).uiState.value
        fun working(queue: ConversationSendQueue) = companionWorking(idle.copy(sendQueue = queue), null)
        assertTrue(working(waiting))
        assertFalse(working(ConversationSendQueue()))
        assertFalse(working(waiting.copy(paused = true)))
        assertFalse(working(waiting.copy(heldByOtherClient = true)))
        assertFalse(working(waiting.copy(items = listOf(next.copy(failure = "failed"), next.copy(id = QueuedSendId("later"))))))
        assertFalse(working(waiting.copy(items = listOf(next.copy(conversationId = QueueConversationId("other"))))))
        assertFalse(working(ConversationSendQueue(queuedOnServer = next)))
    }
}
