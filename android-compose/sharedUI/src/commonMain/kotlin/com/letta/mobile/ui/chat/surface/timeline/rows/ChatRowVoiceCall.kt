package com.letta.mobile.ui.chat.surface.timeline.rows

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.letta.mobile.data.chat.voicecall.VoiceCallLine
import com.letta.mobile.data.chat.voicecall.VoiceCallRecord
import com.letta.mobile.data.chat.voicecall.VoiceCallSpeaker
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.rows_role_you
import com.letta.mobile.sharedui.resources.rows_voice_call_cut_off
import com.letta.mobile.sharedui.resources.rows_voice_call_ended
import com.letta.mobile.sharedui.resources.rows_voice_call_meta
import com.letta.mobile.sharedui.resources.rows_voice_call_omitted
import com.letta.mobile.sharedui.resources.rows_voice_call_voice
import com.letta.mobile.ui.components.LineFrame
import com.letta.mobile.ui.components.LineText
import com.letta.mobile.ui.components.line.LineDisclosure
import com.letta.mobile.ui.components.line.LineRail
import com.letta.mobile.ui.components.titleStyle
import com.letta.mobile.ui.icons.LettaIcons
import com.letta.mobile.ui.theme.ChatBubbleShapes
import com.letta.mobile.ui.theme.ChatRowSpacing
import com.letta.mobile.ui.theme.ChatRowType
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.LettaMotionTokens
import com.letta.mobile.ui.theme.LocalReducedMotion
import com.letta.mobile.ui.theme.lettaUserBubble
import org.jetbrains.compose.resources.stringResource

/*
 * A live voice call, where it ended in the conversation. The host files each finished call as the
 * conversation's own message so the agent remembers it; the chat never shows that message's markup.
 * It draws one quiet line on the header rail: the call-ended glyph, "Voice call ended", the call's
 * length and the time it ended, and the chevron that opens the transcript. Open, the transcript reads
 * as the conversation it was: the person's words in their tonal bubble on the person's side, the
 * voice's words on the agent's side under a "Voice" label, a reply the person cut off marked so.
 */

// Test tags of the voice-call row (top-level constants: this package is at its type cap).
internal const val VOICE_CALL_ROW_TAG = "chat-voice-call-row"
internal const val VOICE_CALL_TOGGLE_TAG = "chat-voice-call-toggle"
internal const val VOICE_CALL_TRANSCRIPT_TAG = "chat-voice-call-transcript"
internal const val VOICE_CALL_USER_LINE_TAG = "chat-voice-call-user-line"
internal const val VOICE_CALL_VOICE_LINE_TAG = "chat-voice-call-voice-line"

/** A finished voice call: its line, and its transcript behind the line's chevron (the row's own reading state). */
@Composable
internal fun VoiceCallRow(record: VoiceCallRecord, modifier: Modifier = Modifier) {
    var expanded by rememberSaveable(record.callId) { mutableStateOf(false) }
    val reducedMotion = LocalReducedMotion.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag(VOICE_CALL_ROW_TAG)
            .then(if (reducedMotion) Modifier else Modifier.animateContentSize(tween(LettaMotionTokens.CONTENT_SIZE_MILLIS))),
    ) {
        VoiceCallLineHeader(record, LineDisclosure(expanded) { expanded = !expanded })
        if (expanded) VoiceCallTranscript(record)
    }
}

@Composable
private fun VoiceCallLineHeader(record: VoiceCallRecord, disclosure: LineDisclosure) {
    val rail = LineRail.Header
    val style = rail.titleStyle()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val twentyFourHour = systemUses24HourClock()
    val endedAt = remember(record.endedAt, twentyFourHour) {
        messageClockLabel(record.endedAt.toString(), twentyFourHour = twentyFourHour)
    }
    val duration = formatDuration(record.durationMs)
    val meta = endedAt?.let { stringResource(Res.string.rows_voice_call_meta, duration, it) } ?: duration
    LineFrame(
        rail = rail,
        tag = VOICE_CALL_TOGGLE_TAG,
        disclosure = disclosure,
        glyph = {
            Icon(LettaIcons.PhoneOff, contentDescription = null, tint = muted, modifier = Modifier.size(ChatRowSpacing.runGlyphSize))
        },
    ) {
        LineText(stringResource(Res.string.rows_voice_call_ended), style, muted, Modifier)
        LineText(meta, style, muted, Modifier.weight(1f, fill = false))
    }
}

@Composable
private fun VoiceCallTranscript(record: VoiceCallRecord) {
    SelectionContainer(Modifier.testTag(VOICE_CALL_TRANSCRIPT_TAG)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = LettaDimens.Space.xs, start = ChatRowSpacing.runStepIndent),
            verticalArrangement = Arrangement.spacedBy(ChatRowSpacing.messagePart),
        ) {
            if (record.startOmitted) {
                Text(
                    text = stringResource(Res.string.rows_voice_call_omitted),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            record.lines.forEach { line ->
                when (line.speaker) {
                    VoiceCallSpeaker.USER -> UserLine(line)
                    VoiceCallSpeaker.VOICE -> VoiceLine(line)
                }
            }
        }
    }
}

/** The person's words: their tonal bubble on their side, as their typed prompts are. */
@Composable
private fun UserLine(line: VoiceCallLine) {
    BoxWithConstraints(Modifier.fillMaxWidth().testTag(VOICE_CALL_USER_LINE_TAG), contentAlignment = Alignment.CenterEnd) {
        Surface(
            modifier = Modifier.widthIn(max = maxWidth * ChatRowSpacing.bubbleMaxWidthFraction),
            shape = ChatBubbleShapes.user(),
            color = lettaUserBubble(MaterialTheme.colorScheme),
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                Modifier.padding(horizontal = ChatRowSpacing.bubblePaddingHorizontal, vertical = ChatRowSpacing.bubblePaddingVertical),
            ) {
                SpeakerLabel(stringResource(Res.string.rows_role_you), line.atMs)
                Text(line.text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** The voice's words: on the agent's side, bubble-less as the agent's prose is, under a "Voice" label. */
@Composable
private fun VoiceLine(line: VoiceCallLine) {
    Box(Modifier.fillMaxWidth().testTag(VOICE_CALL_VOICE_LINE_TAG)) {
        Column(Modifier.fillMaxWidth(ChatRowSpacing.bubbleMaxWidthFraction)) {
            SpeakerLabel(stringResource(Res.string.rows_voice_call_voice), line.atMs)
            Text(line.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            if (line.cutOff) {
                Text(
                    text = stringResource(Res.string.rows_voice_call_cut_off),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** "You · 0:42": who spoke and when in the call, small and muted. */
@Composable
private fun SpeakerLabel(speaker: String, atMs: Long) {
    Text(
        text = "$speaker · ${formatElapsedClock(atMs / MILLIS_IN_SECOND)}",
        style = ChatRowType.roleLabel,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private const val MILLIS_IN_SECOND = 1_000L
