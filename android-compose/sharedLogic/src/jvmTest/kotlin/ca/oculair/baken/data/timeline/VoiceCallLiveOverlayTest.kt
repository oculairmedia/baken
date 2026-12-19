package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.chat.voicecall.VoiceCallFixtures
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.ToolCall
import ca.oculair.baken.data.model.ToolCallMessage
import ca.oculair.baken.data.model.UserMessage
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.ui.common.GroupPosition
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The live overlay applies the voice-call acknowledgement rule once, to the whole turn, before settled rows leave it: a
 * turn that did something (a tool call) and then said "Done." keeps its reply even after the tool call has settled.
 */
class VoiceCallLiveOverlayTest {
    private val entry = UserMessage(
        id = "entry", contentRaw = JsonPrimitive(VoiceCallFixtures.entry()), date = "2026-12-10T23:32:06Z",
        otid = "voice-call-${VoiceCallFixtures.CALL_ID}", runId = "run-1",
    )
    private val tool = ToolCallMessage(
        id = "tool", toolCalls = listOf(ToolCall(id = "call-1", name = "Bash", arguments = "{}")),
        date = "2026-12-10T23:32:07Z", runId = "run-1",
    )
    private fun reply(text: String, id: String = "reply") = AssistantMessage(
        id = id, contentRaw = JsonPrimitive(text), date = "2026-12-10T23:32:08Z", runId = "run-1",
    )

    private fun settledRow(identity: String) = CanonicalTimelinePresentation.Row(
        TimelineMessageId(identity), 1L,
        ChatRenderItem.Single(ca.oculair.baken.data.model.UiMessage(identity, "assistant", "settled", timestamp = ""), GroupPosition.None),
        serverId = identity,
    )

    private fun texts(items: List<ChatRenderItem>) = items.flatMap { it.messagesInOrder() }.map { it.content }.filter { it.isNotEmpty() }

    private suspend fun kotlinx.coroutines.test.TestScope.liveTurn(
        settledBeforeReading: List<String>,
        expectedFiling: Boolean,
        vararg frames: ca.oculair.baken.data.model.LettaMessage,
    ): List<ChatRenderItem> {
        val coordinator = CanonicalTimelineCoordinator(InMemoryTimelineStore(), unexpectedTimelineTransport())
        val owner = coordinator.acquire(TimelineScope("backend", "conversation"))
        val presentation = CanonicalTimelinePresentation.open(coordinator, owner, backgroundScope)
        val fence = coordinator.beginLive(owner)
        frames.forEach { assertTrue(coordinator.ingest(owner, fence, TimelineStreamFrame.Message(hostStamped(it)))) }
        runCurrent()
        presentation.onResidentRows(settledBeforeReading.map(::settledRow))
        runCurrent()
        val live = presentation.live.value
        assertEquals(
            fence to expectedFiling,
            presentation.filingDecision.value,
            "Notification classification must retain the complete turn",
        )
        presentation.close()
        return live
    }

    @Test
    fun consecutiveCallsKeepDistinctFilingDecisions() = runTest {
        val coordinator = CanonicalTimelineCoordinator(InMemoryTimelineStore(), unexpectedTimelineTransport())
        val owner = coordinator.acquire(TimelineScope("backend", "conversation"))
        val presentation = CanonicalTimelinePresentation.open(coordinator, owner, backgroundScope)
        repeat(2) { index ->
            val fence = coordinator.beginLive(owner)
            val frame = TimelineStreamFrame.Message(hostStamped(entry.copy(id = "entry-$index", otid = "voice-call-$index")))
            assertTrue(coordinator.ingest(owner, fence, frame))
            runCurrent()
            assertEquals(fence to true, presentation.filingDecision.value)
            assertTrue(presentation.filingRecheck(fence)())
        }
        presentation.close()
    }

    @Test
    fun aSubstantiveAnswerAfterNavigationOverridesTheInitialFiling() = runTest {
        val coordinator = CanonicalTimelineCoordinator(InMemoryTimelineStore(), unexpectedTimelineTransport())
        val owner = coordinator.acquire(TimelineScope("backend", "conversation"))
        val presentation = CanonicalTimelinePresentation.open(coordinator, owner, backgroundScope)
        val fence = coordinator.beginLive(owner)
        assertTrue(coordinator.ingest(owner, fence, TimelineStreamFrame.Message(hostStamped(entry))))
        runCurrent()
        val recheck = presentation.filingRecheck(fence)
        assertTrue(recheck())
        presentation.close()
        val answer = reply("I booked your appointment for tomorrow and sent you the confirmation.")
        assertTrue(coordinator.ingest(owner, fence, TimelineStreamFrame.Message(hostStamped(answer))))
        assertEquals(false, recheck())
    }

    @Test
    fun aReplyAfterAnActionSurvivesTheActionSettlingFirst() = runTest {
        val live = liveTurn(listOf("tool", "tc-call-1"), false, entry, tool, reply("Done."))

        assertTrue("Done." in texts(live), "the agent acted and then spoke: the reply stays, saw ${texts(live)}")
    }

    @Test
    fun aBareAcknowledgementWithNothingSettledIsStillHidden() = runTest {
        val live = liveTurn(emptyList(), true, entry, reply("Noted."))

        assertEquals(emptyList(), texts(live).filter { it == "Noted." })
        assertTrue(live.isNotEmpty(), "the call's own row is still there")
    }
}
