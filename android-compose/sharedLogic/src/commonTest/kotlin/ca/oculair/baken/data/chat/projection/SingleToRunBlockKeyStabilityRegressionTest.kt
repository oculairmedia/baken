package ca.oculair.baken.data.chat.projection

import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.ui.common.GroupPosition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Shared regression guard for letta-mobile-w9l3: an assistant message with a unique runId rendered
 * as [ChatRenderItem.Single] must preemptively adopt `run-$runId` as its LazyColumn item key so
 * promoting it to [ChatRenderItem.RunBlock] when a sibling message arrives mid-stream preserves
 * slot identity with zero unmount/remount flicker.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
class SingleToRunBlockKeyStabilityRegressionTest {

    @Test
    fun singletonAssistantRunAdoptsRunKeyBeforePromotionToRunBlock() {
        val reasoning = UiMessage(
            id = "msg-reasoning-1",
            role = "assistant",
            content = "Checking timeline...",
            timestamp = "2026-04-26T00:00:01Z",
            runId = "run-w9l3",
            isReasoning = true,
        )
        val reply = UiMessage(
            id = "msg-assistant-1",
            role = "assistant",
            content = "Done.",
            timestamp = "2026-04-26T00:00:02Z",
            runId = "run-w9l3",
        )

        val beforePromotion = groupMessagesForRender(listOf(reasoning to GroupPosition.None))
        val singleItem = assertIs<ChatRenderItem.Single>(beforePromotion.single())

        val afterPromotion = groupMessagesForRender(
            listOf(
                reply to GroupPosition.First,
                reasoning to GroupPosition.Last,
            ),
        )
        val runBlockItem = assertIs<ChatRenderItem.RunBlock>(afterPromotion.single())

        assertEquals(runBlockItem.key, singleItem.key)
        assertEquals("run-w9l3", runBlockItem.runId)
    }
}
