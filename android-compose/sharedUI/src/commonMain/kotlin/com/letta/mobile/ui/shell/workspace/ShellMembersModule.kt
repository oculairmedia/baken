package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.letta.mobile.data.settings.SettingsSectionModel
import com.letta.mobile.ui.settings.LocalSettingsChipOpener
import com.letta.mobile.ui.settings.SettingsModelSection
import com.letta.mobile.ui.shell.modules.UnavailableModule
import com.letta.mobile.ui.theme.LettaDimens
import kotlinx.coroutines.flow.StateFlow

/** The test tag of a members module drawing the host's section. */
internal const val SHELL_MEMBERS_MODULE_TAG = "shell-members-module"

/**
 * Where a members module placed anywhere in the shell reads the constellation's devices: the
 * section the host builds over its core node (the roster, and an admin's invite, admit and revoke),
 * the same one its Settings page draws. Null (the default) is a host without a core node, whose
 * members modules show as unavailable.
 */
val LocalShellMembers = staticCompositionLocalOf<StateFlow<SettingsSectionModel>?> { null }

/**
 * The constellation's devices as a shell module, at whatever size its place gives it: the host's
 * [LocalShellMembers] section, scrolling inside the module. Each device's held agents are chips that
 * [onOpenAgent] opens by agent id (held-agents-v1 HA-12); Settings draws the same chips plain. A host
 * without a section shows the shell's unavailable module.
 */
@Composable
internal fun ShellMembersModule(modifier: Modifier, onOpenAgent: (String) -> Unit = {}) {
    val members = LocalShellMembers.current
    if (members == null) {
        UnavailableModule(modifier)
        return
    }
    val model by members.collectAsState()
    Column(
        modifier
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .verticalScroll(rememberScrollState())
            .padding(LettaDimens.Space.lg)
            .testTag(SHELL_MEMBERS_MODULE_TAG),
    ) {
        CompositionLocalProvider(LocalSettingsChipOpener provides onOpenAgent) {
            SettingsModelSection(model)
        }
    }
}
