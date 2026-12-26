package ca.oculair.baken.data.settings

import ca.oculair.baken.data.node.diagnostics.CoreDiagnosticsSource
import kotlinx.coroutines.flow.Flow

/**
 * What Settings shows of a device's opt-in core node: the switch that runs it, and its read-only
 * diagnostics while it runs (null while it does not).
 */
class CoreNodeSettings(val optIn: SettingValue<Boolean>, val diagnostics: Flow<CoreDiagnosticsSource?>)

/** The Developer group's core node section: one switch, off until the user turns it on. */
fun coreNodeOptInSection(enabled: Boolean, onChange: (Boolean) -> Unit): SettingsSectionModel = SettingsSectionModel(
    key = CORE_NODE_OPT_IN_SECTION_KEY,
    title = "Core node",
    rows = listOf(
        SettingsRow.Toggle(
            key = "core-node-enabled",
            title = "Run the core node",
            checked = enabled,
            supporting = "Runs the Rust core here as a light node: it holds membership and replicas and runs no agents (preview).",
            onChange = onChange,
        ),
    ),
)

internal const val CORE_NODE_OPT_IN_SECTION_KEY = "core-node-opt-in"
