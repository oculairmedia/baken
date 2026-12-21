package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import com.composables.icons.lucide.ChartPie
import com.composables.icons.lucide.Lucide
import ca.oculair.baken.data.context.ContextWindowUsage
import ca.oculair.baken.data.context.ContextWindowUsageState
import ca.oculair.baken.data.context.formatContextPercent
import ca.oculair.baken.data.context.formatContextTokens
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_context_empty
import ca.oculair.baken.sharedui.resources.composer_context_label
import ca.oculair.baken.sharedui.resources.composer_context_loading_value
import ca.oculair.baken.sharedui.resources.composer_context_measuring
import ca.oculair.baken.sharedui.resources.composer_context_show_breakdown
import ca.oculair.baken.sharedui.resources.composer_context_title
import ca.oculair.baken.sharedui.resources.composer_context_total
import ca.oculair.baken.sharedui.resources.composer_context_total_share
import ca.oculair.baken.sharedui.resources.composer_context_unknown_total
import ca.oculair.baken.sharedui.resources.composer_context_unknown_value
import ca.oculair.baken.ui.theme.ChatComposerDimens
import ca.oculair.baken.ui.context.ContextUsageBar
import ca.oculair.baken.ui.context.ContextUsageRows
import ca.oculair.baken.ui.context.animatedContextUsage
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import org.jetbrains.compose.resources.stringResource
import ca.oculair.baken.ui.components.foundation.LettaClickTarget
import ca.oculair.baken.ui.components.foundation.lettaClickable

/**
 * The composer's context-window indicator and breakdown popover: how much of the agent's window
 * this conversation occupies, by the sections the server itemises, with the rest as free
 * space. Lifted from desktop's DesktopComposerContextUsage.
 *
 * It is a reading, not a menu: a pie and "Context 12%" in the footer's own quiet type, with no
 * chip surface and no chevron. Hovering names the totals (the host's tooltip); clicking opens the
 * itemised breakdown, which no tooltip could hold.
 */
@Composable
internal fun ComposerContextIndicator(reading: ContextWindowUsageState, compact: Boolean = false) {
    // Changing numbers travel to their new values, never snap.
    val state = reading.copy(usage = animatedContextUsage(reading.usage))
    var open by remember { mutableStateOf(false) }
    Box {
        LocalLettaHost.current.tooltip(contextSummaryText(state)) {
            ContextIndicator(
                text = if (compact) contextChipValue(state) else stringResource(Res.string.composer_context_label, contextChipValue(state)),
                compact = compact,
                onClick = { open = !open },
            )
        }
        if (open) {
            ComposerPopover(
                width = ChatComposerDimens.contextPopoverWidth,
                onDismiss = { open = false },
                testTag = ComposerTestTags.CONTEXT_POPOVER,
            ) {
                ContextUsageBody(state)
            }
        }
    }
}

/** The pie and its reading, in the hint line's type; clickable, but drawn as text. */
@Composable
private fun ContextIndicator(text: String, compact: Boolean, onClick: () -> Unit) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .lettaClickable(
                role = Role.Button,
                onClickLabel = stringResource(Res.string.composer_context_show_breakdown),
                target = LettaClickTarget.Inline,
                onClick = onClick,
            )
            .padding(horizontal = LettaDimens.Space.xs, vertical = LettaDimens.Space.hair)
            .testTag(ComposerTestTags.CONTEXT_CHIP),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!compact) Icon(
            imageVector = Lucide.ChartPie,
            contentDescription = null,
            modifier = Modifier.size(LettaDimens.Control.iconSm),
            tint = tint,
        )
        Text(text = text, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1)
    }
}

/** The tooltip's line: the totals, or why there are none yet. */
@Composable
private fun contextSummaryText(state: ContextWindowUsageState): String {
    val usage = state.usage ?: return contextPlaceholderText(state)
    return "${stringResource(Res.string.composer_context_title)}: ${contextTotalText(usage)}"
}

@Composable
private fun contextPlaceholderText(state: ContextWindowUsageState): String = when {
    state.loading -> stringResource(Res.string.composer_context_measuring)
    else -> state.error ?: stringResource(Res.string.composer_context_empty)
}

@Composable
private fun contextChipValue(state: ContextWindowUsageState): String {
    val usage = state.usage
    return when {
        usage != null && usage.maxTokens > 0 -> formatContextPercent(usage.usedFraction)
        // A total with no known window: show the count rather than a share of nothing.
        usage != null && usage.usedTokens > 0 -> formatContextTokens(usage.usedTokens)
        state.loading -> stringResource(Res.string.composer_context_loading_value)
        else -> stringResource(Res.string.composer_context_unknown_value)
    }
}

@Composable
private fun ContextUsageBody(state: ContextWindowUsageState) {
    Column(modifier = Modifier.padding(horizontal = LettaDimens.Space.lg, vertical = LettaDimens.Space.xs)) {
        ContextUsageHeader(state.usage)
        val usage = state.usage
        if (usage == null) {
            ContextUsagePlaceholder(state)
        } else {
            // No window, no scale: the bar would only be invented, so the rows stand alone.
            if (usage.maxTokens > 0) {
                Box(modifier = Modifier.height(LettaDimens.Space.md))
                ContextUsageBar(usage)
            }
            Box(modifier = Modifier.height(LettaDimens.Space.md))
            ContextUsageRows(usage)
        }
    }
}

@Composable
private fun ContextUsageHeader(usage: ContextWindowUsage?) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(Res.string.composer_context_title),
            style = LettaTextStyles.labelSemibold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (usage != null) {
            Text(
                text = contextTotalText(usage),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun contextTotalText(usage: ContextWindowUsage): String {
    val used = formatContextTokens(usage.usedTokens)
    return if (usage.maxTokens > 0) {
        stringResource(
            Res.string.composer_context_total_share,
            used,
            formatContextTokens(usage.maxTokens),
            formatContextPercent(usage.usedFraction),
        )
    } else {
        stringResource(Res.string.composer_context_total, used, stringResource(Res.string.composer_context_unknown_total))
    }
}

@Composable
private fun ContextUsagePlaceholder(state: ContextWindowUsageState) {
    Text(
        text = contextPlaceholderText(state),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = LettaDimens.Space.sm),
    )
}
