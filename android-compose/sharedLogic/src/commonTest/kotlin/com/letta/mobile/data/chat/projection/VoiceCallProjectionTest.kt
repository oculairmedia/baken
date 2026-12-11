package com.letta.mobile.data.chat.projection

import com.letta.mobile.data.chat.voicecall.VoiceCallFixtures
import com.letta.mobile.data.chat.voicecall.VoiceCallSpeaker
import com.letta.mobile.data.model.ToolCall
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.timeline.TimelineEvent
import com.letta.mobile.data.timeline.TimelineMessageType
import com.letta.mobile.data.timeline.parseTimelineInstant
import kotlinx.collections.immutable.persistentListOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A live voice call's journal entry projects to a voice-call row; the agent's bare acknowledgement of it (the turn the
 * entry opened) leaves the timeline, while a substantive answer stays.
 */
class VoiceCallProjectionTest {
    private var position = 0.0

    private fun event(
        type: TimelineMessageType,
        content: String,
        id: String,
        runId: String? = null,
        otid: String = "",
        toolCalls: List<ToolCall> = emptyList(),
    ) = TimelineEvent.Confirmed(
        position = ++position,
        otid = otid,
        content = content,
        serverId = id,
        messageType = type,
        date = parseTimelineInstant("2026-12-10T23:32:06Z"),
        runId = runId,
        stepId = null,
        toolCalls = persistentListOf(*toolCalls.toTypedArray()),
    )

    private fun entry(id: String = "entry") = event(
        TimelineMessageType.USER, VoiceCallFixtures.entry(), id, otid = "voice-call-${VoiceCallFixtures.CALL_ID}",
    )

    private fun project(vararg events: TimelineEvent.Confirmed): List<UiMessage> = events.mapNotNull { timelineEventToUiMessage(it) }

    private fun shown(vararg events: TimelineEvent.Confirmed): List<UiMessage> =
        buildChatRenderModel(project(*events), ChatDisplayMode.Interactive).visibleMessages

    @Test
    fun aJournalEntryProjectsToAVoiceCallRowWithoutItsMarkup() {
        val message = assertNotNull(timelineEventToUiMessage(entry()))

        val call = assertNotNull(message.voiceCall)
        assertEquals(VoiceCallFixtures.CALL_ID, call.callId)
        assertEquals(125_000L, call.durationMs)
        assertEquals(
            listOf(VoiceCallSpeaker.USER, VoiceCallSpeaker.VOICE, VoiceCallSpeaker.USER, VoiceCallSpeaker.VOICE),
            call.lines.map { it.speaker },
        )
        assertEquals(listOf(false, true, false, false), call.lines.map { it.cutOff })
        assertEquals("user", message.role, "it still opens the turn it started")
        assertEquals("", message.content, "no path can show the entry's markup or its instruction")
        assertEquals("voice-call-${VoiceCallFixtures.CALL_ID}", message.clientMessageId)
    }

    @Test
    fun theBareAcknowledgementAndItsThoughtsAreHidden() {
        val messages = shown(
            event(TimelineMessageType.USER, "Hi", "prompt-1", otid = "prompt-1"),
            event(TimelineMessageType.ASSISTANT, "Hello! How can I help?", "reply-1", runId = "run-1"),
            entry(),
            event(TimelineMessageType.REASONING, "The call is filed; I answer only Noted.", "think-2", runId = "run-2"),
            event(TimelineMessageType.ASSISTANT, "Noted.", "reply-2", runId = "run-2"),
            event(TimelineMessageType.ASSISTANT, " ", "blank-2", runId = "run-2"),
        )

        assertEquals(listOf("prompt-1", "reply-1", "entry"), messages.map { it.id })
        assertTrue(messages.none { it.content.contains("Noted") || it.content.contains("voice_call") })
    }

    @Test
    fun theNextTurnAfterTheAcknowledgementIsShown() {
        val messages = shown(
            entry(),
            event(TimelineMessageType.ASSISTANT, "Noted.", "reply-2", runId = "run-2"),
            event(TimelineMessageType.USER, "And another thing", "prompt-3", otid = "prompt-3"),
            event(TimelineMessageType.ASSISTANT, "Noted.", "reply-3", runId = "run-3"),
        )
        assertEquals(listOf("entry", "prompt-3", "reply-3"), messages.map { it.id }, "the rule follows the turn, not the words")
    }

    @Test
    fun aSubstantiveReplyIsShown() {
        val long = "Noted. I also set the dentist reminder for noon tomorrow like you asked."
        assertEquals(
            listOf("entry", "reply-2"),
            shown(entry(), event(TimelineMessageType.ASSISTANT, long, "reply-2", runId = "run-2")).map { it.id },
        )
        val acted = shown(
            entry(),
            event(
                TimelineMessageType.TOOL_CALL, "", "tool-2", runId = "run-2",
                toolCalls = listOf(ToolCall(id = "c1", name = "Bash", arguments = "{}")),
            ),
            event(TimelineMessageType.ASSISTANT, "Noted.", "reply-2", runId = "run-2"),
        )
        assertEquals(listOf("entry", "tool-2", "reply-2"), acted.map { it.id }, "an action means the agent did something real")
    }

    @Test
    fun aMalformedBlockFallsBackToTheRawText() {
        val raw = VoiceCallFixtures.entry(lines = listOf("not a transcript line"))
        val message = assertNotNull(timelineEventToUiMessage(event(TimelineMessageType.USER, raw, "odd")))
        assertNull(message.voiceCall)
        assertEquals(raw, message.content)
        val following = shown(
            event(TimelineMessageType.USER, raw, "odd"),
            event(TimelineMessageType.ASSISTANT, "Noted.", "reply", runId = "run-1"),
        )
        assertEquals(listOf("odd", "reply"), following.map { it.id }, "no entry, so nothing is hidden")
    }

    @Test
    fun aBlockWithoutItsInstructionKeepsEveryWordAsText() {
        val raw = VoiceCallFixtures.entry(instruction = null)
        val message = assertNotNull(timelineEventToUiMessage(event(TimelineMessageType.USER, raw, "odd")))
        assertNull(message.voiceCall)
        assertEquals(raw, message.content, "the first spoken line is not an instruction, so nothing is dropped")
        assertTrue(message.content.contains("Can you remind me to call the dentist tomorrow?"))
    }

    @Test
    fun theIncrementalCacheHidesTheAcknowledgementToo() {
        val cache = IncrementalChatRenderItemsCache()
        val messages = project(entry(), event(TimelineMessageType.ASSISTANT, "Noted.", "reply-2", runId = "run-2"))
        val items = cache.renderItems(messages, ChatDisplayMode.Interactive, ChatMessageListChange.Full)
        assertEquals(listOf("entry"), items.flatMap { it.messagesInOrder() }.map { it.id })
    }

    @Test
    fun theNewestTurnFilingACallRaisesNoReplyNotification() {
        assertTrue(endsWithVoiceCallAcknowledgement(project(entry())))
        assertTrue(endsWithVoiceCallAcknowledgement(project(entry(), event(TimelineMessageType.ASSISTANT, "Noted.", "r", runId = "run"))))
        assertFalse(
            endsWithVoiceCallAcknowledgement(
                project(entry(), event(TimelineMessageType.ASSISTANT, "Noted. And I booked the dentist for noon tomorrow.", "r")),
            ),
        )
        assertFalse(endsWithVoiceCallAcknowledgement(project(event(TimelineMessageType.ASSISTANT, "Noted.", "r"))))
    }
}
