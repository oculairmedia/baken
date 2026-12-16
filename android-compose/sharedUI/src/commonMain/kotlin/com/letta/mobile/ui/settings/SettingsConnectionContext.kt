package com.letta.mobile.ui.settings

import androidx.compose.runtime.Immutable
import com.letta.mobile.data.model.LettaConfig

/**
 * The saved-backend context used to order the first Settings card. Connection is deliberately
 * separate: a failed connection does not make a configured device look like first-run setup.
 */
@Immutable
data class SettingsConnectionContext(
    val activeConfig: LettaConfig?,
    val configs: List<LettaConfig> = emptyList(),
) {
    val presentation: SettingsConnectionPresentation
        get() = when {
            activeConfig == null && configs.isEmpty() -> SettingsConnectionPresentation.NoActiveNoSaved
            activeConfig == null -> SettingsConnectionPresentation.NoActiveWithSaved
            activeConfig.mode == LettaConfig.Mode.LOCAL -> SettingsConnectionPresentation.Local
            // A blank remote config is the legacy producer's first-run placeholder, not a host.
            activeConfig.serverUrl.isBlank() -> SettingsConnectionPresentation.NoActiveNoSaved
            else -> SettingsConnectionPresentation.Remote
        }
}

/** The configured-backend shape, independent of whether its session is currently reachable. */
enum class SettingsConnectionPresentation {
    NoActiveNoSaved,
    NoActiveWithSaved,
    Local,
    Remote,
}
