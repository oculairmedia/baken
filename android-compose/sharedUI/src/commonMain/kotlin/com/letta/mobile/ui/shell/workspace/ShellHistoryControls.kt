package com.letta.mobile.ui.shell.workspace

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.shell_history_back
import com.letta.mobile.sharedui.resources.shell_history_forward
import com.letta.mobile.ui.components.foundation.LettaButtonIcon
import com.letta.mobile.ui.components.foundation.LettaIconButton
import com.letta.mobile.ui.host.LettaInput
import com.letta.mobile.ui.host.LocalLettaHost
import com.letta.mobile.ui.icons.LettaIcons
import com.letta.mobile.ui.theme.LettaDimens
import org.jetbrains.compose.resources.stringResource

/** The current workspace history availability and the actions to step in each direction. */
@Immutable
data class ShellHistoryControls(
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val onBack: () -> Unit = {},
    val onForward: () -> Unit = {},
)

@Composable
internal fun ShellHistoryButtons(history: ShellHistoryControls) {
    val rightToLeft = LocalLayoutDirection.current == LayoutDirection.Rtl
    ShellHistoryButton(
        icon = LettaButtonIcon(
            imageVector = if (rightToLeft) LettaIcons.ArrowForward else LettaIcons.ArrowBack,
            contentDescription = stringResource(Res.string.shell_history_back),
        ),
        enabled = history.canGoBack,
        onClick = history.onBack,
        tag = ShellWorkspaceHeaderTags.HISTORY_BACK,
    )
    ShellHistoryButton(
        icon = LettaButtonIcon(
            imageVector = if (rightToLeft) LettaIcons.ArrowBack else LettaIcons.ArrowForward,
            contentDescription = stringResource(Res.string.shell_history_forward),
        ),
        enabled = history.canGoForward,
        onClick = history.onForward,
        tag = ShellWorkspaceHeaderTags.HISTORY_FORWARD,
    )
}

@Composable
private fun ShellHistoryButton(icon: LettaButtonIcon, enabled: Boolean, onClick: () -> Unit, tag: String) {
    val host = LocalLettaHost.current
    val size = if (host.input == LettaInput.Touch) LettaDimens.Control.minTouchTarget else LettaDimens.Control.iconButtonLg
    val glyph = icon.glyph.copy(tint = MaterialTheme.colorScheme.historyArrowTint(enabled))
    host.tooltip(icon.contentDescription) {
        LettaIconButton(icon.copy(size = size, glyph = glyph), onClick, Modifier.testTag(tag), enabled = enabled)
    }
}

internal fun ColorScheme.historyArrowTint(enabled: Boolean): Color {
    val foreground = if (onSurface.luminance() > surfaceContainerLow.luminance()) Color.White else onSurface
    return if (enabled) foreground else foreground.copy(alpha = LettaDimens.Alpha.disabled)
}
