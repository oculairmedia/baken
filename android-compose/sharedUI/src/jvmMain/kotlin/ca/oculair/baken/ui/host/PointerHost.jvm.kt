package ca.oculair.baken.ui.host

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.window.LocalSecondaryWindowHost
import ca.oculair.baken.ui.window.LocalDesktopWindowOwner
import ca.oculair.baken.ui.window.OwnedDesktopAlert
import ca.oculair.baken.ui.window.SecondaryWindowSpec
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.components.foundation.LettaIconStyle
import ca.oculair.baken.ui.components.foundation.LettaIcon
import ca.oculair.baken.ui.components.foundation.LettaDivider
import androidx.compose.ui.semantics.Role
import ca.oculair.baken.ui.components.foundation.LettaMenuItem
import ca.oculair.baken.ui.text.SeparateRootSelection
import ca.oculair.baken.ui.text.nativeContextMenusActive
import dev.nucleusframework.application.contextmenu.ContextMenuIcon
import dev.nucleusframework.application.contextmenu.NucleusContextMenuDivider
import dev.nucleusframework.application.contextmenu.NucleusContextMenuItem

/**
 * The desktop pointer host: the shared pointer containers and hover tooltips ([LettaHost.Pointer]) plus
 * what only a desktop window can do: right-click row menus and confirmations that pop out as their own
 * undecorated window. [timeLabel] formats a hover card's raw timestamp.
 */
fun LettaHost.Companion.desktopPointer(timeLabel: (String) -> String): LettaHost = Pointer.copy(
    alert = { spec, content -> AlertWindow(spec, content) },
    hoverCard = pointerHoverCard(timeLabel),
    rowMenu = { items, content ->
        val native = nativeContextMenusActive()
        ContextMenuArea(items = { desktopContextMenuItems(items, native) }) { content() }
    },
)

internal fun desktopContextMenuItems(items: List<LettaMenuItem>, native: Boolean): List<ContextMenuItem> =
    if (native) {
        buildList {
            items.forEachIndexed { index, item ->
                if (index == items.lastIndex && index > 0 && item.icon == LettaIcons.Delete) add(NucleusContextMenuDivider)
                add(item.toNativeContextMenuItem())
            }
        }
    } else {
        items.filter { it.enabled }.map { ContextMenuItem(it.label, it.onClick) }
    }

private fun LettaMenuItem.toNativeContextMenuItem(): ContextMenuItem {
    val nativeIcon = when (icon) {
        LettaIcons.Copy -> ContextMenuIcon.Copy
        LettaIcons.Delete -> ContextMenuIcon.Delete
        else -> null
    }
    return NucleusContextMenuItem(label = label, enabled = enabled, icon = nativeIcon, onClick = onClick)
}

/**
 * An alert as a real, separate desktop window: it pops out of the app rather than dimming the page.
 * Undecorated, with its own draggable title bar and close button; sized to its content. Where this
 * composition cannot open windows (tests, previews) it is the in-window pointer alert instead.
 */
@Composable
private fun AlertWindow(spec: PaneSpec, content: @Composable ColumnScope.() -> Unit) {
    val windows = LocalSecondaryWindowHost.current ?: return LettaHost.Pointer.alert(spec, content)
    val width = if (spec.size.width == Dp.Unspecified) LettaDimens.Pane.alertWidth else spec.size.width
    // A window that must be answered has no close of its own (no title-bar X, Alt+F4 does nothing).
    val close = spec.keyDismiss()
    val window = SecondaryWindowSpec(title = spec.title.orEmpty(), size = DpSize(width, Dp.Unspecified), popOut = true)
    val body: @Composable (Modifier) -> Unit = { dragArea ->
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(LettaDimens.Stroke.hairline, MaterialTheme.colorScheme.outlineVariant),
            modifier = spec.modifier.testTag(LettaPaneTags.ALERT),
        ) {
            Column {
                AlertTitleBar(dragArea, spec.title.orEmpty(), close)
                LettaDivider()
                Column(Modifier.padding(top = LettaDimens.Space.lg).then(rememberPaneFocus(close)).then(spec.testTag?.let { Modifier.testTag(it) } ?: Modifier)) {
                    SeparateRootSelection { content() }
                }
            }
        }
    }
    // Alert is the host's blocking question. Its purpose independently controls dismissal.
    if (LocalDesktopWindowOwner.current != null) {
        OwnedDesktopAlert(window, onCloseRequest = { close?.invoke() }, content = body)
    } else {
        windows.Window(window, onCloseRequest = { close?.invoke() }, content = body)
    }
}

@Composable
private fun AlertTitleBar(dragArea: Modifier, title: String, onDismiss: (() -> Unit)?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(dragArea)
            .height(LettaDimens.Control.actionButton)
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = LettaDimens.Space.lg),
        )
        onDismiss?.let { close ->
            Box(
                modifier = Modifier
                    .size(width = LettaDimens.Orb.railSlotWidth, height = LettaDimens.Control.actionButton)
                    .clickable(onClickLabel = "Close", role = Role.Button, onClick = close),
                contentAlignment = Alignment.Center,
            ) {
                val glyph = LettaIconStyle(tint = MaterialTheme.colorScheme.onSurfaceVariant)
                LettaIcon(LettaIcons.Close, contentDescription = "Close", style = glyph)
            }
        }
    }
}
