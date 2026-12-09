package com.letta.mobile.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.letta.mobile.data.node.diagnostics.CoreDiagnostics
import com.letta.mobile.data.node.diagnostics.CoreDiagnosticsSource
import com.letta.mobile.data.settings.CoreNodeSettings
import com.letta.mobile.data.settings.SettingsContribution
import com.letta.mobile.data.settings.SettingsGroup
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.SettingsSectionModel
import com.letta.mobile.data.settings.coreNodeOptInSection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

/**
 * A device's opt-in core node in Settings: its switch in the Developer group and, while the node
 * runs, the same read-only roster the desktop shows. Nothing when [settings] is null.
 */
@Composable
fun rememberCoreNodeSettings(settings: CoreNodeSettings?): List<SettingsContribution> {
    if (settings == null) return emptyList()
    val enabled by settings.optIn.current.collectAsState()
    val toggle = SettingsContribution(SettingsGroup.Developer, coreNodeOptInSection(enabled, settings.optIn::set))
    return listOfNotNull(toggle, rememberCoreNodeDiagnostics(settings.diagnostics))
}

/** A read-only Settings section for an available diagnostic core, using the shared Settings rows. */
@Composable
fun rememberCoreNodeDiagnostics(source: Flow<CoreDiagnosticsSource?>?): SettingsContribution? {
    if (source == null) return null
    val diagnostics by source.collectAsState(initial = null)
    val reader = diagnostics ?: return null
    var contribution by remember(reader) { mutableStateOf<SettingsContribution?>(null) }
    LaunchedEffect(reader) {
        contribution = try {
            reader.read().asContribution()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            null
        }
    }
    return contribution
}

private fun CoreDiagnostics.asContribution(): SettingsContribution {
    val rows = buildList {
        add(SettingsRow.Info("core-node-id", "Node ID", nodeId))
        add(SettingsRow.Info("core-constellation-id", "Constellation ID", constellationId))
        for (member in members) {
            val title = member.name?.let { "$it (${member.status.lowercase()})" }
                ?: "Member (${member.status.lowercase()})"
            add(SettingsRow.Info("core-member-${member.nodeId}", title, member.nodeId))
        }
    }
    return SettingsContribution(SettingsGroup.About, SettingsSectionModel("core-node", "Core node", rows))
}
