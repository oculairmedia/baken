package ca.oculair.baken.ui.settings

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.settings.AppearanceSettings
import ca.oculair.baken.data.settings.ChatSettings
import ca.oculair.baken.data.settings.NotificationSettings
import ca.oculair.baken.data.settings.SettingsContribution
import ca.oculair.baken.data.settings.SettingsGroup
import ca.oculair.baken.data.shell.ShellSettingsSection
import ca.oculair.baken.ui.pairing.InstallAndPairBindings
import ca.oculair.baken.ui.shell.header.HeaderControls
import ca.oculair.baken.ui.shell.header.HeaderNav
import ca.oculair.baken.ui.shell.header.ShellHeader
import ca.oculair.baken.ui.shell.header.pageBarTitle
import ca.oculair.baken.ui.host.LocalHostTitlesPage
import ca.oculair.baken.ui.shell.scaffold.LettaPageScaffold

/** What the Settings page shows: the saved backend, its connection (null hides it) and the anchor to open on. */
@Immutable
data class SettingsPageState(
    val config: LettaConfig,
    val connection: BackendConnectionStatus? = null,
    val section: ShellSettingsSection? = null,
    /** The host's saved backends, where it keeps more than one; null edits [config] alone. */
    val saved: SavedBackends? = null,
    /** The real repository state; distinguishes no active backend from a temporary blank editor. */
    val connectionContext: SettingsConnectionContext = SettingsConnectionContext(config, saved?.configs.orEmpty()),
)

/**
 * The platform services behind the page's sections. [backend] is always there; every other port
 * is optional and a missing one leaves its rows out. [contributions] are the platform's own
 * sections (the desktop's bundled runtime, Android's on-device model), placed in their group.
 */
class SettingsPageServices(
    val backend: BackendSettingsActions,
    val pairing: InstallAndPairBindings? = null,
    val appearance: AppearanceSettings? = null,
    val chat: ChatSettings? = null,
    val notifications: NotificationSettings? = null,
    val onOpenProviders: (() -> Unit)? = null,
    val contributions: List<SettingsContribution> = emptyList(),
) {
    /** Every eligible group, including platform sections, in display order. */
    internal fun pageGroups(mode: LettaConfig.Mode, hasSavedToken: Boolean = false): PageGroups {
        val forMode = contributions.filter { it.showForMode == null || it.showForMode == mode }
        val groups = SettingsGroup.entries
            .map { group -> group to forMode.filter { it.group == group } }
            .filter { (group, sections) -> hasStandardSection(group, hasSavedToken) || sections.isNotEmpty() }
        return PageGroups(groups)
    }

    /** Whether [group] has a standard section here (the Backend one always does). */
    private fun hasStandardSection(group: SettingsGroup, hasSavedToken: Boolean): Boolean = when (group) {
        SettingsGroup.Backend -> true
        SettingsGroup.Appearance -> true
        SettingsGroup.Chat -> chat?.isEmpty == false
        SettingsGroup.Notifications -> notifications?.attention != null
        SettingsGroup.Providers -> onOpenProviders != null
        SettingsGroup.Danger -> hasSavedToken || backend.onIrohIdentityReset != null
        SettingsGroup.About, SettingsGroup.Developer -> false
    }
}

internal class PageGroups(val groups: List<Pair<SettingsGroup, List<SettingsContribution>>>)

internal object SettingsPageTags {
    const val PAGE = "settings-page"
    const val PAIRING = "settings-pairing"
    const val GROUP_PREFIX = "settings-group-"
    const val SEARCH = "settings-search"
    const val SEARCH_EMPTY = "settings-search-empty"
    const val SEARCH_RESULTS = "settings-search-results"
    const val SEARCH_HIT_PREFIX = "settings-search-hit-"
    const val RAIL = "settings-rail"
    const val RAIL_PREFIX = "settings-rail-"
    const val CHIPS = "settings-chips"
    const val CHIP_PREFIX = "settings-chip-"
    const val CONTENT = "settings-content"
}

/**
 *  (hard cut S10) / the one Settings page of every client
 * (Android, desktop, web), drawn through ShellPage's Settings destination. Groups in page order:
 * Backend (mode, status, address, test connection, pairing, the platform's runtime sections), Chat,
 * Appearance, Notifications, Providers, Diagnostics & about, Developer, and the Danger zone last.
 * The layout follows the width ([SettingsLayout]); the search filters rows across every section. The
 * page owns its insets through [LettaPageScaffold] (edge to edge on Android); [SettingsPageState.section]
 * scrolls to its anchor on open.
 */
@Composable
internal fun SettingsPage(
    state: SettingsPageState,
    services: SettingsPageServices,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
) {
    LettaPageScaffold(
        modifier = modifier.testTag(SettingsPageTags.PAGE),
        containerColor = MaterialTheme.colorScheme.background,
        // Under a window header that already names the page, a bar with no Back would be empty.
        header = if (onBack == null && LocalHostTitlesPage.current) {
            null
        } else {
            {
                ShellHeader(
                    title = pageBarTitle("Settings"),
                    controls = HeaderControls(nav = onBack?.let { HeaderNav.Back(it) } ?: HeaderNav.None),
                )
            }
        },
    ) { insets ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(insets)) {
            rememberSettingsPageModel(state, services).Body(SettingsLayout.of(maxWidth))
        }
    }
}

/** Where the page's deep-link anchors open. */
internal object SettingsAnchors {
    /** The group an anchor opens on. */
    fun groupOf(section: ShellSettingsSection): SettingsGroup = when (section) {
        ShellSettingsSection.Pairing -> SettingsGroup.Backend
        ShellSettingsSection.Backend -> SettingsGroup.Backend
        ShellSettingsSection.Chat -> SettingsGroup.Chat
        ShellSettingsSection.Appearance -> SettingsGroup.Appearance
        ShellSettingsSection.Notifications -> SettingsGroup.Notifications
        ShellSettingsSection.Providers -> SettingsGroup.Providers
        ShellSettingsSection.About -> SettingsGroup.About
        ShellSettingsSection.Developer -> SettingsGroup.Developer
        ShellSettingsSection.Danger -> SettingsGroup.Danger
    }

    /** Whether [section] scrolls [group] into view; Pairing anchors its own card inside Backend instead. */
    fun scrollsTo(section: ShellSettingsSection?, group: SettingsGroup): Boolean =
        section != null && section != ShellSettingsSection.Pairing && groupOf(section) == group
}
