package ca.oculair.baken.ui.shell.execution

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import ca.oculair.baken.data.node.control.profile.AgentProfileActions
import ca.oculair.baken.data.node.control.profile.AgentProfileSheetState
import ca.oculair.baken.data.node.control.profile.ModelProfileOption
import ca.oculair.baken.ui.components.foundation.LettaBusyBar
import ca.oculair.baken.ui.components.foundation.LettaInlineNotice
import ca.oculair.baken.ui.components.foundation.LettaNestedCard
import ca.oculair.baken.ui.components.foundation.LettaNotice
import ca.oculair.baken.ui.components.foundation.LettaStatusLabel
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaPanelTone
import ca.oculair.baken.ui.theme.tokens.LettaStatusTone

/**
 * Host seam for per-agent "Use a profile for this agent". Null (the default) means the host offers no
 * profile assignment action on `missing_profiles` refusal rows.
 */
internal val LocalAgentProfileActions = staticCompositionLocalOf<AgentProfileActions?> { null }

/** Test tags for the "Use a profile for this agent" sheet. */
internal object UseProfileSheetTags {
    const val SHEET = "shell-execution-profile-sheet"
    const val CURRENT_HANDLE = "shell-execution-profile-current"
    const val PROFILE_PREFIX = "shell-execution-profile-option-"
    const val CREATE_TOGGLE = "shell-execution-profile-create-toggle"
    const val CREATE_ID = "shell-execution-profile-create-id"
    const val CREATE_NAME = "shell-execution-profile-create-name"
    const val CREATE_BINDING = "shell-execution-profile-create-binding"
    const val CONFIRM = "shell-execution-profile-confirm"
    const val CANCEL = "shell-execution-profile-cancel"
    const val ERROR = "shell-execution-profile-error"
}

/** Callbacks wired into [UseProfileSheet]. */
internal class UseProfileSheetControls(
    val onSelectExisting: (ModelProfileOption) -> Unit,
    val onSetCreating: (Boolean) -> Unit,
    val onEditId: (String) -> Unit,
    val onEditName: (String) -> Unit,
    val onEditBinding: (String) -> Unit,
    val onCancel: () -> Unit,
    val onConfirm: () -> Unit,
)

/**
 * Quiet tonal sheet shown when the person taps "Use a profile for this agent" on a `missing_profiles` refusal row.
 * Shows the agent's current raw model handle (preserved until confirmation), lets the person pick an existing shared
 * profile or create a new one, and moves the agent only after explicit confirmation.
 */
@Composable
internal fun UseProfileSheet(
    state: AgentProfileSheetState,
    controls: UseProfileSheetControls,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(LettaDimens.Space.lg)
            .testTag(UseProfileSheetTags.SHEET),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
    ) {
        Text(
            ProfileSheetCopy.TITLE,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        state.currentHandle?.takeIf(String::isNotBlank)?.let { CurrentHandleCard(it) }
        if (state.loading || state.saving) LettaBusyBar(Modifier.fillMaxWidth())
        state.error?.let { message ->
            LettaInlineNotice(LettaNotice(message, LettaPanelTone.Error, contentTag = UseProfileSheetTags.ERROR))
        }
        if (!state.loading) {
            ExistingProfilesSection(state, controls)
            if (state.canCreate) CreateProfileSection(state, controls)
            if (!state.canCreate && state.error == null) {
                Text(
                    if (state.profiles.isEmpty()) "No profiles are available on the paired host."
                    else "Check the profile is configured on both devices. The model change remains even if the move fails.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        SheetActionsRow(state, controls)
    }
}

@Composable
private fun CurrentHandleCard(currentHandle: String) {
    LettaNestedCard(Modifier.fillMaxWidth().testTag(UseProfileSheetTags.CURRENT_HANDLE)) {
        Column(Modifier.padding(LettaDimens.Space.md), verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
            Text(
                ProfileSheetCopy.CURRENT_MODEL_LABEL,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(currentHandle, style = MaterialTheme.typography.bodyMedium)
            Text(
                ProfileSheetCopy.PRESERVED_NOTE,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ExistingProfilesSection(state: AgentProfileSheetState, controls: UseProfileSheetControls) {
    if (state.profiles.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
        state.profiles.forEach { option ->
            ProfileOptionRow(
                option = option,
                selected = !state.creating && state.selectedProfileId == option.id,
                paired = !state.canCreate,
                onSelect = { controls.onSelectExisting(option) },
            )
        }
    }
}

@Composable
private fun ProfileOptionRow(option: ModelProfileOption, selected: Boolean, paired: Boolean, onSelect: () -> Unit) {
    LettaNestedCard(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .testTag(UseProfileSheetTags.PROFILE_PREFIX + option.id),
    ) {
        Row(
            Modifier.padding(LettaDimens.Space.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            RadioButton(selected = selected, onClick = onSelect)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
                Text(option.displayName, style = MaterialTheme.typography.titleSmall)
                Text(
                    option.qualifiedHandle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val (label, tone) = when {
                    paired && option.boundOnHost -> "Bound on paired host" to LettaStatusTone.Success
                    paired -> "Binding unknown" to LettaStatusTone.Warning
                    option.configuredLocally -> ProfileSheetCopy.CONFIGURED_HERE to LettaStatusTone.Success
                    else -> ProfileSheetCopy.NOT_CONFIGURED_HERE to LettaStatusTone.Warning
                }
                LettaStatusLabel(label, tone)
            }
        }
    }
}

@Composable
private fun CreateProfileSection(state: AgentProfileSheetState, controls: UseProfileSheetControls) {
    if (!state.creating) {
        TextButton(
            onClick = { controls.onSetCreating(true) },
            modifier = Modifier.testTag(UseProfileSheetTags.CREATE_TOGGLE),
        ) { Text(ProfileSheetCopy.CREATE_NEW) }
        return
    }
    LettaNestedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(LettaDimens.Space.md), verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
            Text(ProfileSheetCopy.CREATE_NEW, style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                value = state.newId,
                onValueChange = controls.onEditId,
                label = { Text(ProfileSheetCopy.ID_LABEL) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag(UseProfileSheetTags.CREATE_ID),
            )
            OutlinedTextField(
                value = state.newName,
                onValueChange = controls.onEditName,
                label = { Text(ProfileSheetCopy.NAME_LABEL) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag(UseProfileSheetTags.CREATE_NAME),
            )
            OutlinedTextField(
                value = state.newBinding,
                onValueChange = controls.onEditBinding,
                label = { Text(ProfileSheetCopy.BINDING_LABEL) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag(UseProfileSheetTags.CREATE_BINDING),
            )
        }
    }
}

@Composable
private fun SheetActionsRow(state: AgentProfileSheetState, controls: UseProfileSheetControls) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = controls.onCancel,
            enabled = !state.saving,
            modifier = Modifier.testTag(UseProfileSheetTags.CANCEL),
        ) { Text(ProfileSheetCopy.CANCEL) }
        val confirmText = if (state.targetName.isNotBlank()) {
            "Use profile and move to ${state.targetName}"
        } else {
            ProfileSheetCopy.CONFIRM_FALLBACK
        }
        FilledTonalButton(
            onClick = controls.onConfirm,
            enabled = state.canConfirm,
            modifier = Modifier.testTag(UseProfileSheetTags.CONFIRM),
        ) { Text(confirmText) }
    }
}

internal object ProfileSheetCopy {
    const val ACTION_LABEL = "Use a profile for this agent"
    const val TITLE = "Use a profile for this agent"
    const val CURRENT_MODEL_LABEL = "Current model"
    const val PRESERVED_NOTE = "Your agent keeps this model until you confirm."
    const val CONFIGURED_HERE = "Configured on this device"
    const val NOT_CONFIGURED_HERE = "Not configured on this device"
    const val CREATE_NEW = "Create a new profile"
    const val ID_LABEL = "Profile ID (e.g. main)"
    const val NAME_LABEL = "Display name"
    const val BINDING_LABEL = "Model on this device"
    const val CANCEL = "Cancel"
    const val CONFIRM_FALLBACK = "Use profile"
}
