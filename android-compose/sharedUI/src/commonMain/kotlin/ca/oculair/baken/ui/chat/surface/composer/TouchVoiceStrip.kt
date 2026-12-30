package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.voice.session.VoiceModeState
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.voice_action_type_message
import ca.oculair.baken.sharedui.resources.voice_card_options
import ca.oculair.baken.sharedui.resources.voice_card_status_muted
import ca.oculair.baken.sharedui.resources.voice_card_speed_value
import ca.oculair.baken.sharedui.resources.voice_settings_pipeline_cascade
import ca.oculair.baken.sharedui.resources.voice_settings_pipeline_host
import ca.oculair.baken.sharedui.resources.voice_settings_title
import ca.oculair.baken.ui.chat.voice.VoiceCardTiming
import ca.oculair.baken.ui.chat.voice.VoiceModeHandle
import ca.oculair.baken.ui.chat.voice.VoiceModeTags
import ca.oculair.baken.ui.components.LettaPopupMenu
import ca.oculair.baken.ui.components.foundation.LettaMenuItem
import ca.oculair.baken.data.voice.session.choice.VoicePipeline
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.TouchComposerDimens
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

internal val LocalVoiceTypingFocus = staticCompositionLocalOf<FocusRequester?> { null }

@Composable
internal fun TouchVoiceStrip(
    handle: VoiceModeHandle,
    state: VoiceModeState,
    reply: String?,
    field: @Composable RowScope.() -> Unit,
) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val requester = remember(handle) { FocusRequester() }
    LaunchedEffect(handle) {
        focus.clearFocus(force = true)
        keyboard?.hide()
    }
    Column(
        Modifier.fillMaxWidth().padding(LettaDimens.Space.sm, LettaDimens.Space.xs).testTag(VoiceModeTags.CARD).semantics {
            voiceOutlineRole = voiceGlowRole(state)
        },
    ) {
        // What was heard and what the agent is saying, as the voice card shows them (failures render below).
        if (state !is VoiceModeState.TurnFailed) {
            val now = rememberStripClock(handle)
            val turnStart = remember(voiceSpeaker(state)) { handle.cardFeed.now() }
            Box(Modifier.fillMaxWidth().padding(horizontal = LettaDimens.Space.xs)) {
                VoiceCardBody(handle, state, reply, remember(now, turnStart) { VoiceCardTiming(now, turnStart) })
            }
        }
        Row(modifier = Modifier.fillMaxWidth().testTag(VoiceStripTags.CONTROLS), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).height(LettaDimens.Control.minTouchTarget).testTag("voice-input-target")
                    .clickable(onClickLabel = stringResource(Res.string.voice_action_type_message)) {
                        requester.requestFocus()
                        keyboard?.show()
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VoiceActivity(handle, state, Modifier.weight(1f))
                CallClock(handle)
            }
            VoiceMuteControls(handle.cardFeed)
            CallOptions(handle)
            EndButton(handle)
        }
        if (state is VoiceModeState.TurnFailed) FailedTurn(handle, state)
        CompositionLocalProvider(LocalVoiceTypingFocus provides requester) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(TouchComposerDimens.itemSpacing),
                content = field,
            )
        }
    }
}

@Composable
private fun CallClock(handle: VoiceModeHandle) {
    val start = remember(handle) { handle.callStartedAt ?: handle.cardFeed.now().also { handle.callStartedAt = it } }
    // The strip only exists while a call runs; clear the start once it ends so the next call starts at zero.
    DisposableEffect(handle) { onDispose { if (!handle.state.value.active) handle.callStartedAt = null } }
    var elapsed by remember(handle) { mutableStateOf(formatElapsed(0L)) }
    LaunchedEffect(handle) {
        while (true) {
            delay(1000L)
            elapsed = formatElapsed(handle.cardFeed.now() - start)
        }
    }
    Text(elapsed, style = MaterialTheme.typography.labelMedium, modifier = Modifier.testTag(VoiceModeTags.CARD_TIMER))
}

@Composable
private fun VoiceActivity(handle: VoiceModeHandle, state: VoiceModeState, modifier: Modifier) {
    val muted = handle.cardFeed.microphoneMute?.on?.collectAsState()?.value == true && state != VoiceModeState.Speaking
    val label = if (muted) stringResource(Res.string.voice_card_status_muted) else stringResource(statusOf(state))
    val tint = when {
        muted -> MaterialTheme.colorScheme.onSurfaceVariant
        state == VoiceModeState.Connecting -> MaterialTheme.colorScheme.tertiary
        state == VoiceModeState.WaitingForReply -> MaterialTheme.colorScheme.secondary
        else -> outlineColor(voiceGlowRole(state))
    }
    val reduced = LocalReducedMotion.current
    val signal = if (muted || reduced) null else handle.glowLevel(state)
    val level = if (state == VoiceModeState.Speaking) handle.playbackLevel else handle.microphoneLevel
    val history = remember(handle, state, muted, reduced) { mutableStateOf(List(16) { 0f }) }
    LaunchedEffect(level, history, signal != null) {
        if (signal != null) level.collect { history.value = history.value.drop(1) + it.coerceIn(0f, 1f) }
    }
    val wave = modifier.padding(horizontal = LettaDimens.Space.xs).height(24.dp).testTag(VoiceModeTags.CARD_STATUS)
    Row(wave.semantics { contentDescription = label }, verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.weight(1f).fillMaxHeight()) {
            val values = history.value
            val step = size.width / values.size
            values.forEachIndexed { index, value ->
                val x = (index + 0.5f) * step
                val amplitude = 1.dp.toPx() + value * size.height * 0.44f
                val thickness = minOf(step * 0.6f, 3.dp.toPx())
                drawLine(tint, Offset(x, center.y - amplitude), Offset(x, center.y + amplitude), thickness, StrokeCap.Round)
            }
        }
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(start = LettaDimens.Space.xs),
        )
    }
}

@Composable
private fun CallOptions(handle: VoiceModeHandle) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("voice-options")) {
            Icon(LettaIcons.MoreVert, stringResource(Res.string.voice_card_options), Modifier.size(LettaDimens.Control.icon))
        }
        val items = buildList {
            handle.pipelineStore?.let { store ->
                val setup by store.setup.collectAsState()
                add(
                    LettaMenuItem(
                        label = stringResource(Res.string.voice_settings_pipeline_cascade),
                        enabled = setup.pipeline != VoicePipeline.CASCADE && handle.canSwitchPipeline,
                        tag = "voice-pipeline-${VoicePipeline.CASCADE.name}",
                        onClick = { handle.switchPipeline(VoicePipeline.CASCADE) },
                    ),
                )
                add(
                    LettaMenuItem(
                        label = stringResource(Res.string.voice_settings_pipeline_host),
                        enabled = setup.pipeline != VoicePipeline.HOST_TRIAGE && handle.canSwitchPipeline,
                        tag = "voice-pipeline-${VoicePipeline.HOST_TRIAGE.name}",
                        onClick = { handle.switchPipeline(VoicePipeline.HOST_TRIAGE) },
                    ),
                )
            }
            handle.cardFeed.speed?.let { speed ->
                val current by speed.value.collectAsState()
                speed.choices.forEach { choice ->
                    val value = speedText(choice.value)
                    add(
                        LettaMenuItem(
                            label = stringResource(Res.string.voice_card_speed_value, value),
                            enabled = choice != current,
                            tag = "${VoiceModeTags.CARD_SPEED}-$value",
                            onClick = { speed.set(choice) },
                        ),
                    )
                }
            }
            add(
                LettaMenuItem(
                    label = stringResource(Res.string.voice_settings_title),
                    tag = "voice-settings",
                    onClick = { handle.setupOpen = true },
                ),
            )
        }
        LettaPopupMenu(
            expanded = open,
            onDismiss = { open = false },
            items = items,
        )
    }
}

/** A frame clock for the transcript's reply progress, as the voice card keeps one. */
@Composable
private fun rememberStripClock(handle: VoiceModeHandle): androidx.compose.runtime.State<Long> {
    val now = remember(handle) { androidx.compose.runtime.mutableLongStateOf(handle.cardFeed.now()) }
    LaunchedEffect(handle) {
        while (true) androidx.compose.animation.core.withInfiniteAnimationFrameNanos { now.longValue = handle.cardFeed.now() }
    }
    return now
}

/** Test tags inside the touch call strip. */
internal object VoiceStripTags {
    /** The single row of call controls: activity, timer, mutes, options and End. */
    const val CONTROLS = "voice-strip-controls"
}
