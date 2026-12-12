@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.surface.timeline.rows

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.chat.voicecall.VoiceCallLine
import com.letta.mobile.data.chat.voicecall.VoiceCallRecord
import com.letta.mobile.data.chat.voicecall.VoiceCallSpeaker
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.SharedMaterialTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A filed live voice call draws as one "Voice call ended" line with the call's length; its chevron opens the transcript,
 * the person's lines and the voice's lines told apart. Renders the collapsed and expanded row, light and dark, to
 * build/voice-call-row-snapshots for review.
 */
class ChatRowVoiceCallUiTest {
    private val record = VoiceCallRecord(
        callId = "call-7f3a",
        startedAt = Instant.parse("2026-12-10T23:30:00Z"),
        endedAt = Instant.parse("2026-12-10T23:32:05Z"),
        lines = listOf(
            VoiceCallLine(VoiceCallSpeaker.USER, 1_000, "Can you remind me to call the dentist tomorrow?"),
            VoiceCallLine(VoiceCallSpeaker.VOICE, 4_000, "Sure, I'll remind you tomorrow morning", cutOff = true),
            VoiceCallLine(VoiceCallSpeaker.USER, 6_000, "Actually make it at noon."),
            VoiceCallLine(VoiceCallSpeaker.VOICE, 118_000, "Noon it is."),
        ),
    )

    private val message = UiMessage(id = "entry", role = "user", content = "", timestamp = "2026-12-10T23:32:06Z", voiceCall = record)

    @Test
    fun theCallIsOneLineWhoseChevronOpensItsTranscript() = runDesktopComposeUiTest {
        setContent { MaterialTheme { ChatMessageRow(message, rowContext(), rowCallbacks()) } }

        onNodeWithText("Voice call ended").assertExists()
        onAllNodesWithText("2m 5s", substring = true).assertCountEquals(1)
        onNodeWithTag(VOICE_CALL_TRANSCRIPT_TAG).assertDoesNotExist()
        onNodeWithTag(ChatRowTestTags.USER_PROMPT).assertDoesNotExist()

        onNodeWithTag(VOICE_CALL_TOGGLE_TAG).performClick()
        onNodeWithTag(VOICE_CALL_TRANSCRIPT_TAG).assertExists()
        onAllNodesWithTag(VOICE_CALL_USER_LINE_TAG).assertCountEquals(2)
        onAllNodesWithTag(VOICE_CALL_VOICE_LINE_TAG).assertCountEquals(2)
        onNodeWithText("Noon it is.").assertExists()
        onAllNodesWithText("Cut off").assertCountEquals(1)
        onAllNodesWithText("voice_call", substring = true).assertCountEquals(0)

        onNodeWithTag(VOICE_CALL_TOGGLE_TAG).performClick()
        onNodeWithTag(VOICE_CALL_TRANSCRIPT_TAG).assertDoesNotExist()
    }

    @Test
    fun rendersCollapsedAndExpandedInBothThemes() {
        listOf(false, true).forEach { dark ->
            listOf(false, true).forEach { expanded -> snapshot(dark, expanded) }
        }
    }

    private fun snapshot(dark: Boolean, expanded: Boolean) = runDesktopComposeUiTest {
        setContent {
            SharedMaterialTheme(darkTheme = dark) {
                Box(Modifier.width(WIDTH).background(MaterialTheme.colorScheme.background).padding(LettaDimens.Space.lg)) {
                    ChatMessageRow(message, rowContext(), rowCallbacks())
                }
            }
        }
        if (expanded) onNodeWithTag(VOICE_CALL_TOGGLE_TAG).performClick()
        write(this, "voice-call-${if (expanded) "expanded" else "collapsed"}-${if (dark) "dark" else "light"}.png")
    }

    private fun write(test: ComposeUiTest, name: String) {
        test.waitForIdle()
        val out = File("build/voice-call-row-snapshots").apply { mkdirs() }.resolve(name)
        ImageIO.write(test.onRoot().captureToImage().toAwtImage(), "png", out)
        assertTrue(out.length() > 0)
    }

    private companion object {
        val WIDTH = 420.dp
    }
}
