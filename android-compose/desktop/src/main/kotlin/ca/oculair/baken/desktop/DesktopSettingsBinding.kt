package ca.oculair.baken.desktop

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.runtime.compositionLocalOf
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.runtime.PermissionModeSettings
import ca.oculair.baken.ui.shell.pages.channels.ChannelsPageSlots
import ca.oculair.baken.ui.shell.pages.channels.ChannelsRefreshActionSlot
import ca.oculair.baken.ui.shell.pages.channels.ChannelsSearchFieldSlot

/** What the desktop's Settings services read: the backend, the bundled runtime, Nucleus and pairing. */
internal data class DesktopSettingsInputs(
    val state: DesktopBootstrapState,
    /** Agent-rail recency window in days; 0 shows every agent. */
    val railRecencyDays: Int = RAIL_RECENCY_DAYS_DEFAULT,
    val nucleus: DesktopNucleusState,
    val localRuntimeProvider: DesktopLocalRuntimeProviderState,
    val localBackendDirectory: DesktopLocalBackendDirectoryState,
    val localRuntime: DesktopLocalRuntimeController,
    val pairing: ca.oculair.baken.ui.pairing.InstallAndPairBindings? = null, // dpv7m.3 install-and-pair card
)

internal data class DestinationNucleusActions(
    val onCheckForUpdates: () -> Unit,
    val onDownloadUpdate: () -> Unit,
    val onInstallUpdate: () -> Unit,
    val onRefreshSystemInfo: () -> Unit,
    val login: ca.oculair.baken.data.desktop.lifecycle.DesktopLoginActions,
    val onTestNotification: () -> Unit,
)

/** What the desktop's Settings services do. */
internal data class DesktopSettingsActions(
    val onConfigSaved: (LettaConfig) -> Unit,
    val onTokenCleared: () -> Unit,
    val onIrohIdentityReset: () -> Unit,
    val onRailRecencyDaysChange: (Int) -> Unit = {},
    /** Opens the Providers page; null while it is not bound ([providersEntry]), so Settings lists Voice. */
    val onOpenProviders: (() -> Unit)? = null,
    /** Settings' Plugins section opens the Plugins destination (letta-mobile-cdgpr.9). */
    val onOpenPlugins: () -> Unit = {},
    /** Whether the host runs plugins; the Plugins section is hidden while it does not (letta-mobile-cdgpr.8). */
    val pluginViews: ca.oculair.baken.data.plugin.view.PluginViewsModel? = null,
    val nucleus: DestinationNucleusActions,
    val localRuntimeProvider: DesktopLocalRuntimeProviderActions,
    val localBackendDirectory: DesktopLocalBackendDirectoryActions,
)

/** The desktop's compact Jewel search field and icon-only refresh in the shared pages' headers. */
internal val DesktopChannelsPageSlots = ChannelsPageSlots(
    searchField = ChannelsSearchFieldSlot { query, onQueryChange, placeholder, modifier ->
        DesktopTextField(value = query, onValueChange = onQueryChange, placeholder = placeholder, modifier = modifier)
    },
    refreshAction = ChannelsRefreshActionSlot { onRefresh, modifier ->
        DesktopIconButton(imageVector = Icons.Outlined.Refresh, contentDescription = "Refresh", onClick = onRefresh, modifier = modifier)
    },
)

/** The persisted default permission mode (letta-mobile-bzvro.13); Settings leaves its row out where none is provided. */
internal val LocalDesktopPermissionModeSettings = compositionLocalOf<PermissionModeSettings?> { null }
