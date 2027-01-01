package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.runtime.Composable
import ca.oculair.baken.ui.context.compactAction
import ca.oculair.baken.ui.context.compactMessage
import androidx.compose.runtime.getValue
import ca.oculair.baken.data.context.ContextWindowUsage
import ca.oculair.baken.ui.context.LocalCompaction
import ca.oculair.baken.sharedui.resources.composer_compact_wait
import ca.oculair.baken.ui.context.checkingResult
import ca.oculair.baken.sharedui.resources.composer_compact_checking
import ca.oculair.baken.sharedui.resources.composer_compact_running

import androidx.compose.runtime.remember
import ca.oculair.baken.data.context.formatContextPercent
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_compact_dismiss
import ca.oculair.baken.sharedui.resources.composer_context_nearly_full
import ca.oculair.baken.sharedui.resources.composer_dismiss_error
import ca.oculair.baken.ui.components.attached.LettaAttachedStatus
import ca.oculair.baken.ui.components.attached.LettaStatusEdge
import ca.oculair.baken.ui.components.foundation.LettaNotice
import ca.oculair.baken.ui.components.foundation.LettaNoticeAction
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.tokens.LettaPanelTone
import org.jetbrains.compose.resources.stringResource

/** At this share of the agent's context window the composer warns that the window is nearly full. */
internal const val COMPOSER_CONTEXT_WARNING_FRACTION: Float = 0.9f

/**
 * What the prompt says about itself right now, attached to it (LettaAttachedStatusFrame), outermost
 * first: the composer's error (a refused attachment, a blocked send) on its top edge with a dismiss,
 * then, where [withContextWarning], a warning on its bottom edge once the context window is
 * [COMPOSER_CONTEXT_WARNING_FRACTION] full. The warning has no dismiss: it goes when the window has room.
 */
@Composable
internal fun composerStatuses(model: ComposerModel, withContextWarning: Boolean): List<LettaAttachedStatus> {
    val error = model.composer.error?.let { message ->
        LettaAttachedStatus(
            notice = LettaNotice(message, tone = LettaPanelTone.Error, contentTag = ComposerTestTags.ERROR),
            edge = LettaStatusEdge.Top,
            dismiss = LettaNoticeAction(
                label = stringResource(Res.string.composer_dismiss_error),
                onClick = model.actions::clearComposerError,
                icon = LettaIcons.Close,
            ),
        )
    }
    val usage = model.composer.contextUsage?.usage?.takeIf { withContextWarning && it.maxTokens > 0 }
    val warning = if (withContextWarning) contextWarning(usage, model.uiState.agentId) else null
    return listOfNotNull(error, warning)
}

@Composable
internal fun contextWarning(usage: ContextWindowUsage?, agent: String?): LettaAttachedStatus? {
    val state = LocalCompaction.current?.takeIf { it.request != null && it.request.agentId.value == agent }
    val fraction = usage?.usedFraction ?: 0f
    if (state?.hidden(fraction) == true) return null
    val message = when {
        state?.checkingResult() == true -> stringResource(Res.string.composer_compact_checking)
        state?.waiting == true -> stringResource(Res.string.composer_compact_wait)
        state?.running == true -> stringResource(Res.string.composer_compact_running)
        state?.outcome != null -> compactMessage(requireNotNull(state.outcome), usage?.maxTokens)
        usage != null && usage.usedFraction >= COMPOSER_CONTEXT_WARNING_FRACTION ->
            stringResource(Res.string.composer_context_nearly_full, formatContextPercent(usage.usedFraction))
        else -> return null
    }
    val icon = when {
        state?.running == true -> LettaIcons.Autorenew
        state?.succeeded == true -> LettaIcons.Check
        else -> null
    }
    val tone = if (icon == null) LettaPanelTone.Warning else LettaPanelTone.Neutral
    return LettaAttachedStatus(
        notice = LettaNotice(message, tone = tone, contentTag = ComposerTestTags.CONTEXT_WARNING),
        icon = icon,
        edge = LettaStatusEdge.Bottom,
        action = state?.let { compactAction(it) },
        dismiss = state?.takeUnless { it.running }?.let {
            LettaNoticeAction(stringResource(Res.string.composer_compact_dismiss), { it.dismiss(fraction) }, icon = LettaIcons.Close)
        },
    )
}

@Composable
internal fun attachedBarStatuses(model: ComposerModel, travel: (() -> Float)?): List<LettaAttachedStatus> {
    val surface = model.surface
    val showWarning by remember(travel, surface.backToChat) {
        androidx.compose.runtime.derivedStateOf { travel?.let { it() > 0f } ?: !surface.backToChat }
    }
    val flush = barPlacement(null, false) == ca.oculair.baken.ui.chat.surface.composer.chatbar.BarPlacement.Flush
    return composerStatuses(model, withContextWarning = showWarning).map { status ->
        if (status.notice.contentTag != ComposerTestTags.CONTEXT_WARNING) status else status.copy(
            edge = if (flush) LettaStatusEdge.Top else LettaStatusEdge.Bottom,
            lineModifier = androidx.compose.ui.Modifier.pageContribution(model.surface),
        )
    }
}
