package ca.oculair.baken.ui.components.foundation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import ca.oculair.baken.ui.theme.tokens.LettaStrokeTokens
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.theme.tokens.LettaPanelTone
import ca.oculair.baken.ui.theme.tokens.LettaSpaceTokens
import androidx.compose.ui.draw.shadow
import ca.oculair.baken.ui.theme.tokens.LettaComponentDimens
import ca.oculair.baken.ui.theme.tokens.LettaShapes

/**
 * A button on a [LettaInlineNotice]: its words, what it does, its test tag, and whether it can be
 * pressed now. A dismiss with an [icon] is the shared icon button (a close mark) labelled [label]
 * instead of a text button.
 */
@Immutable
internal data class LettaNoticeAction(
    val label: String,
    val onClick: () -> Unit,
    val tag: String = "",
    val enabled: Boolean = true,
    val icon: ImageVector? = null,
)

/**
 * What a [LettaInlineNotice] says: [message] (under an optional [title]) in [tone]'s panel; [contentTag]
 * goes on the content row inside the panel, for tests. An [elevated] notice floats over the page (an
 * overlay banner) and casts the floating notice's shadow.
 */
@Immutable
internal data class LettaNotice(
    val message: String,
    val tone: LettaPanelTone = LettaPanelTone.Info,
    val title: String? = null,
    val contentTag: String = "",
    val elevated: Boolean = false,
)

/**
 * The one inline banner: a [LettaNotice] in a borderless [LettaPanel] of its tone, with an optional
 * [action] (an outlined button) and [dismiss] (a text button). With a title it leads with the tone's
 * glyph. Replaces the pages' private banner composables; the shared LettaInlineError is this at
 * [LettaPanelTone.Error] with a retry.
 *
 * Use it for a note that stays in the page's layout ("Read only while offline", "Sign in to sync"),
 * or, [LettaNotice.elevated], for the overlay host's banner over the page; a transient message is a
 * snackbar. [modifier] goes on the panel.
 */
@Composable
internal fun LettaInlineNotice(
    notice: LettaNotice,
    modifier: Modifier = Modifier,
    action: LettaNoticeAction? = null,
    dismiss: LettaNoticeAction? = null,
) {
    val tone = notice.tone
    val title = notice.title
    val shadow = if (notice.elevated) Modifier.shadow(LettaComponentDimens.floatingNoticeElevation, LettaShapes.panel) else Modifier
    LettaPanel(modifier = modifier.fillMaxWidth().then(shadow), tone = tone) {
        NoticeLayout(
            modifier = Modifier
                .testTag(notice.contentTag)
                .padding(if (title == null) LettaSpaceTokens.md else LettaSpaceTokens.lg),
            words = { NoticeWords(notice) },
            buttons = {
                action?.let {
                    OutlinedButton(
                        onClick = it.onClick,
                        enabled = it.enabled,
                        modifier = Modifier.testTag(it.tag),
                        colors = panelActionColors(),
                        border = BorderStroke(LettaStrokeTokens.hairline, LocalContentColor.current),
                    ) { Text(it.label) }
                }
                dismiss?.let { NoticeDismiss(it) }
            },
        )
    }
}

@Composable
private fun NoticeWords(notice: LettaNotice) {
    val title = notice.title
    Row(horizontalArrangement = Arrangement.spacedBy(LettaSpaceTokens.md), verticalAlignment = Alignment.CenterVertically) {
        if (title != null) LettaIcon(notice.tone.glyph, contentDescription = null)
        Column(verticalArrangement = Arrangement.spacedBy(LettaSpaceTokens.hair)) {
            title?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
            Text(
                text = notice.message,
                style = MaterialTheme.typography.bodyMedium,
                color = notice.tone.contentColor(),
            )
        }
    }
}

/**
 * [words] beside the [buttons]; when the buttons would leave a wrapping text less than half of the
 * width, the text takes the whole width and the buttons go below it, at the end.
 */
@Composable
private fun NoticeLayout(
    modifier: Modifier,
    words: @Composable () -> Unit,
    buttons: @Composable () -> Unit,
) {
    val gap = LettaSpaceTokens.md
    Layout(
        modifier = modifier,
        content = {
            words()
            Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) { buttons() }
        },
    ) { (text, row), limits ->
        val width = limits.maxWidth
        val loose = limits.copy(minWidth = 0, minHeight = 0)
        val actions = row.measure(loose)
        val taken = if (actions.width == 0) 0 else actions.width + gap.roundToPx()
        val beside = (width - taken).coerceAtLeast(0)
        val wraps = text.maxIntrinsicWidth(limits.maxHeight) > beside
        val stacked = wraps && beside * 2 < width
        val body = text.measure(loose.copy(maxWidth = if (stacked) width else beside))
        val below = body.height + LettaSpaceTokens.sm.roundToPx()
        val height = if (stacked) below + actions.height else maxOf(body.height, actions.height)
        layout(width, height) {
            body.placeRelative(0, if (stacked) 0 else (height - body.height) / 2)
            actions.placeRelative(width - actions.width, if (stacked) below else (height - actions.height) / 2)
        }
    }
}

@Composable
private fun NoticeDismiss(dismiss: LettaNoticeAction) {
    val icon = dismiss.icon
    if (icon != null) {
        LettaIconButton(
            LettaButtonIcon(icon, dismiss.label),
            onClick = dismiss.onClick,
            modifier = Modifier.testTag(dismiss.tag),
            enabled = dismiss.enabled,
        )
    } else {
        TextButton(
            onClick = dismiss.onClick,
            enabled = dismiss.enabled,
            modifier = Modifier.testTag(dismiss.tag),
            colors = panelActionColors(),
        ) { Text(dismiss.label) }
    }
}

private val LettaPanelTone.glyph: ImageVector
    get() = when (this) {
        LettaPanelTone.Error -> LettaIcons.Error
        LettaPanelTone.Warning -> LettaIcons.Warning
        LettaPanelTone.Neutral, LettaPanelTone.Info -> LettaIcons.Info
    }

/** Transparent actions inherit the container's contrasting foreground, not the page accent. */
@Composable
internal fun panelActionColors() = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)
