package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.data.runtime.PermissionModeRuntime
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_permission_mode
import ca.oculair.baken.sharedui.resources.composer_permission_mode_accept_edits
import ca.oculair.baken.sharedui.resources.composer_permission_mode_accept_edits_hint
import ca.oculair.baken.sharedui.resources.composer_permission_mode_changing
import ca.oculair.baken.sharedui.resources.composer_permission_mode_failed
import ca.oculair.baken.sharedui.resources.composer_permission_mode_item
import ca.oculair.baken.sharedui.resources.composer_permission_mode_not_saved
import ca.oculair.baken.sharedui.resources.composer_permission_mode_on_start
import ca.oculair.baken.sharedui.resources.composer_permission_mode_runtime_host
import ca.oculair.baken.sharedui.resources.composer_permission_mode_runtime_host_unknown
import ca.oculair.baken.sharedui.resources.composer_permission_mode_runtime_local
import ca.oculair.baken.sharedui.resources.composer_permission_mode_standard
import ca.oculair.baken.sharedui.resources.composer_permission_mode_standard_hint
import ca.oculair.baken.sharedui.resources.composer_permission_mode_strict
import ca.oculair.baken.sharedui.resources.composer_permission_mode_strict_hint
import ca.oculair.baken.sharedui.resources.composer_permission_mode_unconfirmed
import ca.oculair.baken.sharedui.resources.composer_permission_mode_unrestricted
import ca.oculair.baken.sharedui.resources.composer_permission_mode_unrestricted_hint
import ca.oculair.baken.ui.chat.ChatColumnMaxWidth
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import ca.oculair.baken.ui.components.foundation.LettaClickTarget
import ca.oculair.baken.ui.components.foundation.StatusGlyph
import ca.oculair.baken.ui.components.foundation.lettaClickable
import ca.oculair.baken.ui.components.line.StatusTone
import ca.oculair.baken.ui.theme.ChatComposerDimens
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.TouchComposerDimens
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Shield
import org.jetbrains.compose.resources.stringResource

// The permission mode is one entry, drawn two ways: a quiet line under the pointer card, and a row of
// the Touch bar's "+" sheet. Both show the mode the server confirmed (or, while a change waits for
// the server's echo, that the change is pending) and open the one popover of the modes. Where the
// owner cannot change the mode the entry stays, disabled, with the reason in the note above the composer.

/** The mode's name as the picker and the settings show it. */
@Composable
internal fun AppServerPermissionMode.displayName(): String = stringResource(
    when (this) {
        AppServerPermissionMode.Standard -> Res.string.composer_permission_mode_standard
        AppServerPermissionMode.AcceptEdits -> Res.string.composer_permission_mode_accept_edits
        AppServerPermissionMode.Strict -> Res.string.composer_permission_mode_strict
        AppServerPermissionMode.Unrestricted -> Res.string.composer_permission_mode_unrestricted
    },
)

/** One line on what the mode does. */
@Composable
internal fun AppServerPermissionMode.description(): String = stringResource(
    when (this) {
        AppServerPermissionMode.Standard -> Res.string.composer_permission_mode_standard_hint
        AppServerPermissionMode.AcceptEdits -> Res.string.composer_permission_mode_accept_edits_hint
        AppServerPermissionMode.Strict -> Res.string.composer_permission_mode_strict_hint
        AppServerPermissionMode.Unrestricted -> Res.string.composer_permission_mode_unrestricted_hint
    },
)

/**
 * What the permission-mode entry shows, wherever it is drawn: [icon], the mode as [label] (pending or
 * unconfirmed when its change is not settled), [title] naming the control, [state] (the mode and the
 * runtime it governs) for screen readers, and whether the owner can change it ([enabled]).
 */
@Immutable
internal class PermissionModeEntry(
    val icon: ImageVector,
    val label: String,
    val title: String,
    val state: String,
    val enabled: Boolean,
)

/** The one [PermissionModeEntry] for [state]: the under-card line and the "+" sheet row both draw it. */
@Composable
internal fun permissionModeEntry(state: ChatPermissionModeUiState): PermissionModeEntry {
    val label = chipText(state, state.shown().displayName())
    val runtimeLabel = state.runtime?.let { permissionModeRuntimeLabel(it) }
    return PermissionModeEntry(
        icon = Lucide.Shield,
        label = label,
        title = stringResource(Res.string.composer_permission_mode),
        state = runtimeLabel?.let { "$label, $it" } ?: label,
        enabled = state.canChange,
    )
}

/**
 * The permission mode as one quiet line under the pointer card: the entry's icon, its label in small
 * muted text (ellipsized, never wrapped), no chevron; pressing it opens [ComposerPermissionModePicker]
 * above it. Its note stays above the composer ([ComposerPermissionModeNoteRow]). One focus stop,
 * announced as the permission mode with the mode (and the runtime it governs) as its state.
 */
@Composable
internal fun ComposerPermissionModeLine(
    state: ChatPermissionModeUiState,
    onSelect: (AppServerPermissionMode) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    var open by remember { mutableStateOf(false) }
    val entry = permissionModeEntry(state)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Box(modifier) {
        Row(
            modifier = Modifier
                .then(if (compact) Modifier.size(TouchComposerDimens.attachButton) else Modifier)
                .clip(if (compact) TouchComposerDimens.controlShape else MaterialTheme.shapes.small)
                .lettaClickable(
                    role = Role.Button,
                    onClickLabel = entry.title,
                    target = LettaClickTarget.Inline,
                    onClick = if (entry.enabled) ({ open = true }) else null,
                )
                .semantics(mergeDescendants = true) {
                    contentDescription = entry.title
                    stateDescription = entry.state
                }
                .testTag(ComposerTestTags.PERMISSION_MODE_LINE)
                .padding(horizontal = LettaDimens.Space.xs, vertical = LettaDimens.Space.hair),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs, Alignment.CenterHorizontally),
        ) {
            val glyph = if (compact) TouchComposerDimens.attachIcon else LettaDimens.Control.iconSm
            Icon(entry.icon, contentDescription = null, tint = muted, modifier = Modifier.size(glyph))
            if (!compact) Text(
                text = entry.label,
                style = MaterialTheme.typography.labelSmall,
                color = muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        ComposerPermissionModePicker(state, open, onSelect, onDismiss = { open = false })
    }
}

/**
 * The modes' popover, above whatever it is composed beside (the line under the card, or the Touch bar's "+"), while
 * [open] and the owner can change the mode. A pick closes it before it is applied.
 */
@Composable
internal fun ComposerPermissionModePicker(
    state: ChatPermissionModeUiState,
    open: Boolean,
    onSelect: (AppServerPermissionMode) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!open || !state.canChange) return
    PermissionModePopover(state, onSelect = { mode -> onDismiss(); onSelect(mode) }, onDismiss = onDismiss)
}

/**
 * The Touch "+" sheet's row for the mode: the entry's icon and label ("Permission mode: Ask for
 * approval"), its state for screen readers, greyed where the owner cannot change it; [onOpenPicker]
 * opens the same popover as the under-card line.
 */
@Composable
internal fun permissionModeSheetItem(state: ChatPermissionModeUiState, onOpenPicker: () -> Unit): TouchSheetItem {
    val entry = permissionModeEntry(state)
    return TouchSheetItem(
        label = stringResource(Res.string.composer_permission_mode_item, entry.label),
        icon = entry.icon,
        onClick = onOpenPicker,
        enabled = entry.enabled,
        stateDescription = entry.state,
    )
}

/** The mode to name: the requested one while it is pending or unconfirmed, else the confirmed one. */
private fun ChatPermissionModeUiState.shown(): AppServerPermissionMode = pending ?: unconfirmed ?: selected

/** The mode's note on its own, above the pointer card or the Touch bar, when there is one to show. */
@Composable
internal fun ComposerPermissionModeNoteRow(state: ChatPermissionModeUiState) {
    if (permissionModeNote(state) == null) return
    Box(modifier = Modifier.widthIn(max = ChatColumnMaxWidth).fillMaxWidth()) {
        ComposerPermissionModeNote(state)
    }
}

@Composable
private fun ComposerPermissionModeNote(state: ChatPermissionModeUiState) {
    val note = permissionModeNote(state) ?: return
    Text(
        text = note,
        style = MaterialTheme.typography.labelSmall,
        color = if (state.unconfirmed != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .padding(horizontal = LettaDimens.Space.sm)
            .testTag(ComposerTestTags.PERMISSION_MODE_NOTE),
    )
}

/** "Host: <node id short>" or "This device's bundled runtime". */
@Composable
internal fun permissionModeRuntimeLabel(runtime: PermissionModeRuntime): String = when (runtime) {
    is PermissionModeRuntime.Host -> runtime.shortId
        ?.let { stringResource(Res.string.composer_permission_mode_runtime_host, it) }
        ?: stringResource(Res.string.composer_permission_mode_runtime_host_unknown)
    PermissionModeRuntime.Local -> stringResource(Res.string.composer_permission_mode_runtime_local)
}

/** The line's text: the mode, as pending or unconfirmed when its change is not settled. */
@Composable
private fun chipText(state: ChatPermissionModeUiState, label: String): String = when {
    state.pending != null -> stringResource(Res.string.composer_permission_mode_changing, label)
    state.unconfirmed != null -> stringResource(Res.string.composer_permission_mode_unconfirmed, label)
    else -> label
}

/** The note above the composer: why the mode is locked, that the last change is unconfirmed, or when a choice applies. */
@Composable
private fun permissionModeNote(state: ChatPermissionModeUiState): String? = state.unavailableReason
    ?: stringResource(Res.string.composer_permission_mode_failed).takeIf { state.unconfirmed != null }
    ?: stringResource(Res.string.composer_permission_mode_not_saved).takeIf { state.notSaved }
    ?: stringResource(Res.string.composer_permission_mode_on_start).takeIf { state.appliesOnStart }

@Composable
private fun PermissionModePopover(
    state: ChatPermissionModeUiState,
    onSelect: (AppServerPermissionMode) -> Unit,
    onDismiss: () -> Unit,
) {
    ComposerPopover(
        width = ChatComposerDimens.permissionModePopoverWidth,
        onDismiss = onDismiss,
        testTag = ComposerTestTags.PERMISSION_MODE_POPOVER,
    ) {
        ComposerPopoverHeader(stringResource(Res.string.composer_permission_mode))
        // letta-mobile-a4tm7: which runtime this governs, so a desktop on its own runtime is not
        // expected to follow a phone on an Iroh host (and two clients of one host visibly share it).
        state.runtime?.let { runtime ->
            Text(
                text = permissionModeRuntimeLabel(runtime),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(start = LettaDimens.Space.lg, end = LettaDimens.Space.lg, bottom = LettaDimens.Space.xs)
                    .testTag(ComposerTestTags.PERMISSION_MODE_RUNTIME),
            )
        }
        state.options.forEach { mode ->
            val selected = mode == state.selected
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(selected = selected, role = Role.RadioButton) { onSelect(mode) }
                    .testTag(ComposerTestTags.PERMISSION_MODE_OPTION + mode.name)
                    .padding(horizontal = LettaDimens.Space.lg, vertical = LettaDimens.Space.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = mode.displayName(), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = mode.description(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (selected) StatusGlyph(StatusTone.Chosen, size = LettaDimens.Control.icon)
            }
        }
    }
}
