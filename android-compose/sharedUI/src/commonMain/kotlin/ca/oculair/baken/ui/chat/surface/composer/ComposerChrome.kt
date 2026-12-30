package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import com.composables.icons.lucide.Folder
import com.composables.icons.lucide.Lucide
import ca.oculair.baken.data.workspace.directory.WorktreePaths
import ca.oculair.baken.data.workspace.directory.devicePathOrNull
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.composer_working_directory
import ca.oculair.baken.sharedui.resources.composer_working_directory_change
import ca.oculair.baken.sharedui.resources.composer_working_directory_loading
import ca.oculair.baken.sharedui.resources.composer_working_directory_unknown
import ca.oculair.baken.sharedui.resources.composer_worktree_badge
import ca.oculair.baken.ui.chat.ChatColumnMaxWidth
import ca.oculair.baken.ui.chat.session.ChatWorkingDirectoryUiState
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.components.foundation.LettaTonalPill
import ca.oculair.baken.ui.theme.pill.LettaPillColors
import org.jetbrains.compose.resources.stringResource
import ca.oculair.baken.ui.components.foundation.LettaClickTarget
import ca.oculair.baken.ui.components.foundation.lettaClickable

/**
 * The coding agent's working directory, with a picker to change it. Lifted from desktop's
 * DesktopWorkingDirectoryRow; picking goes through the host (the shared working-directory
 * picker), which reports the choice back via ChatActions.changeWorkingDirectory.
 */
@Composable
internal fun ComposerWorkingDirectoryRow(
    state: ChatWorkingDirectoryUiState,
    onPick: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .widthIn(max = ChatColumnMaxWidth)
            .fillMaxWidth()
            .lettaClickable(role = Role.Button, target = LettaClickTarget.Inline, onClick = onPick?.takeIf { !state.isLoading })
            .testTag(ComposerTestTags.WORKING_DIRECTORY)
            .padding(horizontal = LettaDimens.Space.sm, vertical = LettaDimens.Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        Icon(
            imageVector = Lucide.Folder,
            contentDescription = stringResource(Res.string.composer_working_directory),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(LettaDimens.Control.iconSm),
        )
        val branch = state.branch
        val path = state.path
        Text(
            text = when {
                state.isLoading -> stringResource(Res.string.composer_working_directory_loading)
                branch != null && path != null -> "$path ($branch)"
                branch != null -> branch
                else -> path ?: stringResource(Res.string.composer_working_directory_unknown)
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // letta-mobile-zxk2n.6: the "in worktree" banner, from the path letta-code put the worktree at.
        WorktreePaths.locate(devicePathOrNull(path))?.let { worktree -> ComposerWorktreeBadge(worktree.name) }
        if (onPick != null) {
            Text(
                text = stringResource(Res.string.composer_working_directory_change),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** The worktree the working directory is in, as a small tonal label beside the path. */
@Composable
private fun ComposerWorktreeBadge(name: String) {
    LettaTonalPill(
        text = stringResource(Res.string.composer_worktree_badge, name),
        colors = LettaPillColors(MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer),
        modifier = Modifier.testTag(ComposerWorktreeTags.BADGE),
    )
}

/** Test tags of the working-directory row's worktree badge. */
internal object ComposerWorktreeTags {
    const val BADGE = "composer-worktree-badge"
}
