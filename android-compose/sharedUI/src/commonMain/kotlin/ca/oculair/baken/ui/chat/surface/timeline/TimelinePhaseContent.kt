package ca.oculair.baken.ui.chat.surface.timeline

import ca.oculair.baken.ui.components.foundation.LettaCard
import ca.oculair.baken.ui.chat.surface.timeline.rows.TimelineStatusGlyph
import ca.oculair.baken.ui.components.line.StatusTone
import ca.oculair.baken.ui.theme.ChatRowCardShape
import ca.oculair.baken.ui.theme.ChatRowInsetShape
import ca.oculair.baken.ui.theme.ChatRowType
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.timeline_error_title
import ca.oculair.baken.sharedui.resources.timeline_subagent_empty
import ca.oculair.baken.sharedui.resources.timeline_subagent_waiting
import ca.oculair.baken.sharedui.resources.timeline_no_conversation_title
import ca.oculair.baken.sharedui.resources.timeline_retry
import ca.oculair.baken.sharedui.resources.timeline_starter_capabilities
import ca.oculair.baken.sharedui.resources.timeline_starter_get_started
import ca.oculair.baken.sharedui.resources.timeline_starter_help
import ca.oculair.baken.sharedui.resources.timeline_starter_limitations
import ca.oculair.baken.sharedui.resources.timeline_welcome_default_agent
import ca.oculair.baken.sharedui.resources.timeline_welcome_greeting
import ca.oculair.baken.sharedui.resources.timeline_welcome_subtitle
import ca.oculair.baken.ui.chat.ChatColumnMaxWidth
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.ChatTimelineDimens
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.components.foundation.LettaSpinner
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Skeleton row pattern: user, agent, user, agent, agent, user, agent (Android MessageSkeletonList). */
private val SkeletonPattern = listOf(true, false, true, false, false, true, false)

/** First-load placeholder (Android MessageSkeletonList). */
@Composable
internal fun TimelineLoadingSkeleton(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(vertical = LettaDimens.Space.sm).testTag(ChatTimelineTags.SKELETON),
    ) {
        SkeletonPattern.forEachIndexed { index, isUser -> SkeletonBubble(isUser = isUser, index = index) }
    }
}

@Composable
private fun SkeletonBubble(isUser: Boolean, index: Int) {
    val pulse = if (LocalReducedMotion.current) null else skeletonPulse(index)
    val maxWidth = if (isUser) ChatTimelineDimens.skeletonUserBubbleMaxWidth else ChatTimelineDimens.skeletonAgentBubbleMaxWidth
    val lines = if (isUser) listOf(1f, 0.8f) else listOf(1f, 0.8f, 0.6f)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = LettaDimens.Space.md, vertical = LettaDimens.Space.xs),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = maxWidth)
                .clip(ChatRowCardShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .graphicsLayer { alpha = pulse?.value ?: 1f }
                .padding(LettaDimens.Space.md),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            lines.forEach { fraction -> SkeletonLine(fraction) }
        }
    }
}

@Composable
private fun skeletonPulse(index: Int) = rememberInfiniteTransition(label = "timelineSkeleton").animateFloat(
    initialValue = ChatTimelineDimens.Alpha.skeletonPulseLow,
    targetValue = ChatTimelineDimens.Alpha.skeletonPulseHigh,
    animationSpec = infiniteRepeatable(
        animation = tween(
            durationMillis = ChatTimelineDimens.skeletonPulseMillis,
            delayMillis = index * ChatTimelineDimens.skeletonStaggerMillis,
        ),
        repeatMode = RepeatMode.Reverse,
    ),
    label = "timelineSkeletonPulse$index",
)

@Composable
private fun SkeletonLine(fraction: Float) {
    Box(
        modifier = Modifier
            .fillMaxWidth(fraction)
            .height(LettaDimens.Space.md)
            .clip(ChatRowInsetShape)
            .background(MaterialTheme.colorScheme.outline.copy(alpha = ChatTimelineDimens.Alpha.skeletonLine)),
    )
}

/**
 * A failed conversation or connection, with a retry (Android
 * ChatScreenErrorContent; desktop ChatStatePanel's failure headline).
 */
@Composable
internal fun TimelineStatusPanel(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize().testTag(ChatTimelineTags.STATUS), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.widthIn(max = ChatColumnMaxWidth).padding(LettaDimens.Space.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.lg),
        ) {
            TimelineStatusGlyph(StatusTone.Failed, size = ChatTimelineDimens.statusIcon)
            Text(
                text = stringResource(Res.string.timeline_error_title),
                style = ChatRowType.panelHeadline,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = ChatTimelineDimens.proseMaxWidth),
            )
            Button(onClick = onRetry) { Text(stringResource(Res.string.timeline_retry)) }
        }
    }
}

/** A settled read-only conversation with no transcript. */
@Composable
internal fun TimelineEmptyState(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().testTag(ChatTimelineTags.EMPTY), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(Res.string.timeline_subagent_empty),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = ChatTimelineDimens.proseMaxWidth).padding(LettaDimens.Space.xl),
        )
    }
}

/** An empty transcript while its read-only conversation is still running. */
@Composable
internal fun TimelineWaitingState(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().testTag(ChatTimelineTags.WAITING), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
            modifier = Modifier.padding(LettaDimens.Space.xl),
        ) {
            LettaSpinner(size = LettaDimens.Control.spinnerLg)
            Text(
                text = stringResource(Res.string.timeline_subagent_waiting),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = ChatTimelineDimens.proseMaxWidth),
            )
        }
    }
}

private class StarterPrompt(val text: StringResource, val icon: ImageVector)

private val StarterPrompts = listOf(
    StarterPrompt(Res.string.timeline_starter_help, LettaIcons.AutoAwesome),
    StarterPrompt(Res.string.timeline_starter_capabilities, LettaIcons.Psychology),
    StarterPrompt(Res.string.timeline_starter_get_started, LettaIcons.Help),
    StarterPrompt(Res.string.timeline_starter_limitations, LettaIcons.Lightbulb),
)

/**
 * The empty conversation (desktop NewConversationWelcome greeting, Android
 * StarterPrompts). A prompt is SENT, not drafted: Android's behaviour, and the one-tap first move.
 */
@Composable
internal fun TimelineWelcome(
    agentName: String,
    hasConversation: Boolean,
    onStarterPrompt: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** The conversation's agent: its mascot greets at hero size above the headline. */
    agentId: String? = null,
    /** The mascot's pencil badge: open the agent's editor. */
    onEditAgent: (() -> Unit)? = null,
) {
    Box(modifier = modifier.fillMaxSize().testTag(ChatTimelineTags.WELCOME), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.widthIn(max = ChatColumnMaxWidth).padding(LettaDimens.Space.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
        ) {
            if (hasConversation) TimelineWelcomeHero(agentId, onEditAgent)
            WelcomeHeadline(agentName, hasConversation)
            Column(verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
                StarterPrompts.forEach { prompt ->
                    StarterPromptCard(text = stringResource(prompt.text), icon = prompt.icon, onClick = onStarterPrompt)
                }
            }
        }
    }
}

@Composable
private fun WelcomeHeadline(agentName: String, hasConversation: Boolean) {
    val title = if (hasConversation) {
        val name = agentName.ifBlank { stringResource(Res.string.timeline_welcome_default_agent) }
        stringResource(Res.string.timeline_welcome_greeting, name)
    } else {
        stringResource(Res.string.timeline_no_conversation_title)
    }
    Text(
        text = title,
        style = ChatRowType.panelHeadline,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
    )
    Text(
        text = stringResource(Res.string.timeline_welcome_subtitle),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.widthIn(max = ChatTimelineDimens.proseMaxWidth).padding(bottom = LettaDimens.Space.sm),
    )
}

@Composable
private fun StarterPromptCard(text: String, icon: ImageVector, onClick: (String) -> Unit) {
    LettaCard(onClick = { onClick(text) }, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = LettaDimens.Space.lg, vertical = LettaDimens.Space.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
        ) {
            // Neutral ink: the brand accent is for the one thing to act on, not four equal suggestions.
            Icon(imageVector = icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text = text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
