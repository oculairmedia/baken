@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.surface.timeline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.chat.voicecall.VoiceCallLine
import com.letta.mobile.data.chat.voicecall.VoiceCallRecord
import com.letta.mobile.data.chat.voicecall.VoiceCallSpeaker
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.ui.chat.render.ChatUiState
import com.letta.mobile.ui.chat.render.ConversationState
import com.letta.mobile.ui.chat.session.ChatSurfaceCapabilities
import com.letta.mobile.ui.chat.session.ChatSurfaceHost
import com.letta.mobile.ui.chat.surface.ChatSurfaceAppearance
import com.letta.mobile.ui.chat.surface.RecordingChatActions
import com.letta.mobile.ui.chat.surface.setPointerContent
import com.letta.mobile.ui.chat.surface.timeline.rows.VOICE_CALL_TOGGLE_TAG
import com.letta.mobile.ui.chat.surface.timeline.rows.VOICE_CALL_TRANSCRIPT_TAG
import com.letta.mobile.ui.chat.surface.timeline.rows.awaitText
import kotlinx.collections.immutable.toPersistentList
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A long call's row, open and shut inside the real timeline list: opening it must not take the other rows away, and
 * shutting it must leave the whole chat where it was, not empty.
 */
class VoiceCallTimelineUiTest {
    private val ready = ChatUiState(conversationState = ConversationState.Ready("c1"), isLoadingMessages = false)

    private val longCall = VoiceCallRecord(
        callId = "call-long",
        startedAt = Instant.parse("2026-12-10T23:00:00Z"),
        endedAt = Instant.parse("2026-12-10T23:40:00Z"),
        lines = (0 until LINES).map { i ->
            VoiceCallLine(
                if (i % 2 == 0) VoiceCallSpeaker.USER else VoiceCallSpeaker.VOICE,
                i * 10_000L,
                "Line $i of the call, " + "with a good many words so it wraps onto several rows of the transcript. ".repeat(3),
            )
        },
        startOmitted = true,
    )

    private val messages = listOf(
        UiMessage(id = "q1", role = "user", content = "Before the call", timestamp = "2026-12-10T22:50:00Z"),
        UiMessage(id = "a1", role = "assistant", content = "Answer before the call", timestamp = "2026-12-10T22:50:10Z"),
        UiMessage(id = "call", role = "user", content = "", timestamp = "2026-12-10T23:40:01Z", voiceCall = longCall),
        UiMessage(id = "q2", role = "user", content = "After the call", timestamp = "2026-12-10T23:50:00Z"),
        UiMessage(id = "a2", role = "assistant", content = "Answer after the call", timestamp = "2026-12-10T23:50:10Z"),
    )

    private fun androidx.compose.ui.test.ComposeUiTest.show() {
        setPointerContent {
            MaterialTheme {
                Box(Modifier.size(width = 420.dp, height = 640.dp)) {
                    ChatTimeline(
                        state = ready.copy(messages = messages.toPersistentList()),
                        pagedTimeline = null,
                        actions = RecordingChatActions(),
                        capabilities = ChatSurfaceCapabilities.Default,
                        host = ChatSurfaceHost(),
                        appearance = ChatSurfaceAppearance(),
                    )
                }
            }
        }
    }

    /** Scrolls the list until the call's header is fully on screen, trying each direction (a reversed list's sign is a detail). */
    private fun androidx.compose.ui.test.ComposeUiTest.scrollToCallHeader() {
        fun onScreen() = onAllNodesWithTag(VOICE_CALL_TOGGLE_TAG).fetchSemanticsNodes()
            .any { it.boundsInRoot.height > 0f && it.boundsInRoot.top >= 0f && it.boundsInRoot.bottom <= VIEWPORT_PX }
        listOf(-SCROLL_STEP_PX, SCROLL_STEP_PX, -SCROLL_STEP_PX).forEach { step ->
            repeat(MAX_SCROLLS) {
                if (onScreen()) return
                onNodeWithTag(ChatTimelineTags.LIST).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, step) }
                waitForIdle()
            }
        }
        error("the call's header never came on screen")
    }

    @Test
    fun openingALongCallKeepsTheChatAndClosingItBringsTheRowsBack() = runComposeUiTest {
        show()
        awaitText("Answer after the call")
        onAllNodesWithTag(VOICE_CALL_TOGGLE_TAG).assertCountEquals(1)
        scrollToCallHeader()
        onNodeWithTag(VOICE_CALL_TOGGLE_TAG).performClick()
        waitForIdle()
        onAllNodesWithTag(VOICE_CALL_TRANSCRIPT_TAG).assertCountEquals(1)
        // One row, one toggle: a call is not the person's prompt, so no sticky copy of it rides over the list.
        onAllNodesWithTag(VOICE_CALL_TOGGLE_TAG).assertCountEquals(1)

        scrollToCallHeader()
        onNodeWithTag(VOICE_CALL_TOGGLE_TAG).performClick()
        waitForIdle()
        onAllNodesWithTag(VOICE_CALL_TRANSCRIPT_TAG).assertCountEquals(0)
        onAllNodesWithTag(VOICE_CALL_TOGGLE_TAG).assertCountEquals(1)
        assertTrue(onAllNodesWithTag(ChatTimelineTags.LIST).fetchSemanticsNodes().isNotEmpty(), "the list is still there")
        // The chat is not empty: the call's neighbours on both sides are drawn again, whichever the viewport holds.
        val drawn = listOf("Before the call", "Answer before the call", "After the call", "Answer after the call")
            .count { onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(drawn >= 2, "closed: the rows around the call are drawn, saw $drawn of 4")
    }

    private companion object {
        /** More than a screenful: sixty lines of several wrapped rows each. */
        const val LINES = 64
        const val MAX_SCROLLS = 80
        const val SCROLL_STEP_PX = 600f
        const val VIEWPORT_PX = 640f
    }
}
