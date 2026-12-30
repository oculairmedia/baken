package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import ca.oculair.baken.ui.components.foundation.LettaSectionLabel
import ca.oculair.baken.ui.theme.ChatComposerDimens
import ca.oculair.baken.ui.theme.LettaDimens

/**
 * A popover above its anchor (the chip it is composed beside), clamped into the window.
 * Lifted from desktop's effort/context popovers; the clamp is desktop's
 * ViewportClampedPopupPositionProvider.
 */
@Composable
internal fun ComposerPopover(
    width: Dp,
    onDismiss: () -> Unit,
    testTag: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    val gapPx = with(LocalDensity.current) { ChatComposerDimens.popoverGap.roundToPx() }
    val provider = remember(gapPx) { AboveAnchorPopupPositionProvider(gapPx) }
    Popup(
        popupPositionProvider = provider,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Surface(
            modifier = Modifier.width(width).testTag(testTag),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(LettaDimens.Stroke.hairline, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = LettaDimens.Space.sm,
        ) {
            Column(modifier = Modifier.padding(vertical = LettaDimens.Space.sm), content = content)
        }
    }
}

/** A popover's section header ("EFFORT"): the shared section label on the popover's inset. */
@Composable
internal fun ComposerPopoverHeader(text: String) {
    LettaSectionLabel(
        text = text,
        contentPadding = PaddingValues(
            start = LettaDimens.Space.lg,
            end = LettaDimens.Space.lg,
            top = LettaDimens.Space.sm,
            bottom = LettaDimens.Space.xs,
        ),
    )
}

/** Places a popup above its anchor's top-left, kept inside the window. */
internal class AboveAnchorPopupPositionProvider(private val gapPx: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        return IntOffset(
            x = anchorBounds.left.coerceIn(0, maxX),
            y = (anchorBounds.top - popupContentSize.height - gapPx).coerceIn(0, maxY),
        )
    }
}
