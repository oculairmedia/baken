package ca.oculair.baken.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.data.node.info.NodeInfoRpc
import ca.oculair.baken.data.settings.SettingsContribution
import ca.oculair.baken.data.settings.SettingsGroup
import ca.oculair.baken.data.shell.ShellSettingsSection
import ca.oculair.baken.ui.chat.voice.LocalVoiceSetup
import ca.oculair.baken.ui.host.LocalOverlayHost
import ca.oculair.baken.ui.host.showPasteBlockedHint
import ca.oculair.baken.ui.pairing.InstallAndPairContent
import ca.oculair.baken.ui.pairing.PairingStrings
import ca.oculair.baken.ui.theme.LettaDimens
import kotlin.math.roundToInt

// letta-mobile-ckmub.3.12.1: the Settings page's body for one frame: the layout for the width,
// the scrolling column of groups (or of search hits), the reader's place for the rail and chips.

/** What one frame of the page draws: the groups, the reader's place in them, and the search. */
@OptIn(ExperimentalFoundationApi::class)
internal class SettingsPageModel(
    private val inputs: StandardSectionInputs,
    /** Every group the page has, in order. */
    private val groups: PageGroups,
    private val scroll: ScrollState,
    private val anchors: SnapshotStateMap<SettingsGroup, Int>,
    private val search: PageSearch,
    private val anchor: OpeningAnchor,
) {
    private val groupList: List<SettingsGroup> get() = groups.groups.map { it.first }

    /** The group in view, for the rail's and the chips' selection. */
    private fun active(slop: Int): SettingsGroup? {
        val tops = groupList.mapNotNull { group -> anchors[group]?.let { group to it } }
        return settingsScrollSpy(tops, scroll.value, scroll.value >= scroll.maxValue, slop)
    }

    @Composable
    fun Body(layout: SettingsLayout) {
        val active = active(with(LocalDensity.current) { LettaDimens.Space.xxl.roundToPx() })
        when (layout) {
            SettingsLayout.Phone -> Content(layout, Modifier.fillMaxSize()) { SettingsSearchField(search.query, search.onQuery) }
            SettingsLayout.Medium -> MediumBody(active)
            SettingsLayout.Wide -> WideBody(active)
        }
    }

    /** The section chips under the search, sticky above the list. */
    @Composable
    private fun MediumBody(active: SettingsGroup?) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            val bar = Modifier.widthIn(max = LettaDimens.Pane.settingsColumnMaxWidth)
                .padding(horizontal = LettaDimens.Space.xl, vertical = LettaDimens.Space.sm)
            SearchAbove(bar) { SettingsChips(groupList, active, search.onOpen) }
            Content(SettingsLayout.Medium, Modifier.weight(1f).fillMaxWidth())
        }
    }

    /** The section rail under the search, beside the list. */
    @Composable
    private fun WideBody(active: SettingsGroup?) {
        Row(Modifier.fillMaxSize()) {
            SearchAbove(Modifier.width(LettaDimens.Pane.navWidth).fillMaxHeight().padding(LettaDimens.Space.lg)) {
                SettingsRail(groupList, active, search.onOpen)
            }
            Content(SettingsLayout.Wide, Modifier.weight(1f).fillMaxHeight())
        }
    }

    /** The search field over the page's section navigation ([nav]). */
    @Composable
    private fun SearchAbove(modifier: Modifier, nav: @Composable () -> Unit) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
            SettingsSearchField(search.query, search.onQuery)
            nav()
        }
    }

    /** The scrolling column of groups (or of search hits), capped at the layout's readable width. */
    @Composable
    private fun Content(layout: SettingsLayout, modifier: Modifier, top: @Composable () -> Unit = {}) {
        BoxWithConstraints(modifier, contentAlignment = Alignment.TopCenter) {
            val viewport = constraints.maxHeight
            Box(Modifier.verticalScroll(scroll).then(anchor.position(scroll)).testTag(SettingsPageTags.CONTENT)) {
                Column(
                    modifier = Modifier
                        .widthIn(max = layout.columnMaxWidth)
                        .fillMaxWidth()
                        .padding(horizontal = layout.gutter, vertical = LettaDimens.Space.lg),
                    verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.lg),
                ) {
                    top()
                    val query = search.query.takeIf { it.isNotBlank() }
                    query?.let { SettingsSearchResults(inputs.searchHits(it), it, search.onOpen) } ?: Groups(viewport)
                }
            }
        }
    }

    @Composable
    private fun Groups(viewport: Int) {
        SubcomposeLayout { constraints ->
            val gap = LettaDimens.Space.lg.roundToPx()
            var height = 0
            val children = groups.groups.asSequence()
                .takeWhile { inputs.measureAll || height < viewport + gap }
                .map { (group, sections) ->
                    val child = subcompose(group) {
                        val place = Modifier.onGloballyPositioned { anchors[group] = it.positionInParent().y.roundToInt() }
                        inputs.Block(group, sections, anchor, place)
                    }.single().measure(constraints.copy(minHeight = 0))
                    height += child.height + gap
                    child
                }.toList()
            anchor.retainFollowingGroup(scroll, children.first().height + gap)
            layout(constraints.maxWidth, height - gap) {
                var y = 0
                children.forEach { child ->
                    child.placeRelative(0, y)
                    y += child.height + gap
                }
            }
        }
    }
}

/** The page's query, and what typing and opening a hit (or a rail tab) do. */
internal class PageSearch(val query: String, val onQuery: (String) -> Unit, val onOpen: (SettingsGroup) -> Unit)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberSettingsPageModel(state: SettingsPageState, services: SettingsPageServices): SettingsPageModel {
    var adding by remember(state.config) { mutableStateOf(false) }
    val editing = if (adding) NewBackend else state.config
    var form by remember(editing) { mutableStateOf(BackendSettingsForm.of(editing)) }
    var query by rememberSaveable { mutableStateOf("") }
    var pending by remember { mutableStateOf<SettingsGroup?>(null) }
    val scroll = rememberScrollState()
    val anchors = remember { mutableStateMapOf<SettingsGroup, Int>() }
    val anchor = remember(state.section) { OpeningAnchor(state.section != null) }
    val afterFirstFrame = rememberAfterFirstFrame()
    val target = pending?.let { anchors[it] }
    LaunchedEffect(pending, target) {
        target?.let {
            scroll.animateScrollTo(it)
            pending = null
        }
    }
    val saved = state.saved?.let { SavedBackendsState(it, adding) { next -> adding = next } }
    val invoker = services.pairing?.rpc
    val nodeRpc = remember(invoker) {
        invoker?.let { call -> NodeInfoRpc { method, params -> call.invoke(method, params) } }
    }
    val node = nodeRpc?.let { rememberNodeHandshake(it, state.connection).nodeRow() }
    val backend = BackendFormState(editing, form, state.connection.takeUnless { adding }, saved, node.takeUnless { adding }) { form = it }
    val search = PageSearch(query, onQuery = { query = it }, onOpen = { group ->
        query = ""
        pending = group
    })
    return SettingsPageModel(
        inputs = StandardSectionInputs(state, services, backend, afterFirstFrame),
        groups = services.pageGroups(form.mode, state.config.accessToken != null),
        scroll = scroll,
        anchors = anchors,
        search = search,
        anchor = anchor,
    )
}

/** Only service activation waits for a frame, never group layout. */
@Composable
private fun rememberAfterFirstFrame(): Boolean {
    val after by produceState(false) {
        withFrameNanos { }
        value = true
    }
    return after
}

/** What the standard sections read, and how a group draws them. */
@OptIn(ExperimentalFoundationApi::class)
internal class StandardSectionInputs(
    private val state: SettingsPageState,
    private val services: SettingsPageServices,
    private val backend: BackendFormState,
    /** Pairing may start after first placement. */
    private val afterFirstFrame: Boolean,
) {
    // Linked openings need all downstream heights for clamping. Otherwise finish offscreen work next frame.
    val measureAll: Boolean get() = afterFirstFrame || state.section != null

    /** Why rows that need a host are locked now: no connected host is known. Null while one is. */
    private val hostLock: String?
        get() = SETTINGS_NEEDS_HOST.takeIf { state.connection.let { it != null && it !is BackendConnectionStatus.Connected } }

    /** The search hits for [query] across every section the page would draw. */
    fun searchHits(query: String): List<SettingsSearchEntry> =
        services.searchEntries(backend.form.mode, state.config.accessToken != null).matching(query)

    /** [anchor] on this modifier when [anchored], so the page can scroll it into view. */
    private fun Modifier.anchoredTo(anchor: OpeningAnchor, anchored: Boolean): Modifier =
        then(if (anchored) anchor.mark else Modifier)

    /**
     * One group: its header, its standard section, then the platform's own sections; the anchored
     * group scrolls into view. While no host is connected, the sections that need one are locked.
     */
    @Composable
    fun Block(group: SettingsGroup, contributions: List<SettingsContribution>, anchor: OpeningAnchor, modifier: Modifier) {
        Column(
            modifier = modifier
                .anchoredTo(anchor, SettingsAnchors.scrollsTo(state.section, group))
                .testTag(SettingsPageTags.GROUP_PREFIX + group.name),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            SettingsGroupHeader(group)
            Section(group, anchor)
            contributions.forEach { contribution ->
                CompositionLocalProvider(LocalSettingsLock provides hostLock?.takeIf { contribution.needsHost }) {
                    SettingsContributionSection(contribution)
                }
            }
        }
    }

    @Composable
    private fun Section(group: SettingsGroup, anchor: OpeningAnchor) {
        when (group) {
            SettingsGroup.Backend -> BackendGroup(anchor)
            SettingsGroup.Appearance -> {
                AccessibilitySettingsSection()
                services.appearance?.let { AppearanceSettingsSection(it) }
                LayoutSettingsSection()
            }
            SettingsGroup.Chat -> {
                services.chat?.let { ChatSettingsSection(it) }
                // Voice mode's setup is listed with the providers; it shows here only where there is no Providers page.
                if (services.onOpenProviders == null) LocalVoiceSetup.current?.let { VoiceSettingsSection(it) }
            }
            SettingsGroup.Notifications -> services.notifications?.let { NotificationSettingsSection(it) }
            SettingsGroup.Providers -> services.onOpenProviders?.let { open ->
                CompositionLocalProvider(LocalSettingsLock provides hostLock) { ProvidersSettingsSection(open) }
            }
            SettingsGroup.Danger -> DangerZoneSection(backend, services.backend)
            SettingsGroup.About, SettingsGroup.Developer -> Unit
        }
    }

    /**
     * The Backend form, then the pairing card, which the Pairing anchor scrolls to.
     * The pairing card is one more [SettingsSection], titled by the join step and its paste hint.
     */
    @Composable
    private fun BackendGroup(anchor: OpeningAnchor) {
        BackendSettingsSection(
            state = backend,
            actions = services.backend,
            presentation = state.connectionContext.presentation,
        )
        services.pairing?.let { pairing ->
            val overlays = LocalOverlayHost.current
            // The section tags itself by its key; the page's Pairing tag and anchor sit on this wrapper.
            Box(Modifier.testTag(SettingsPageTags.PAIRING).anchoredTo(anchor, state.section == ShellSettingsSection.Pairing)) {
                SettingsSection(SettingsHeader(PAIRING_SECTION_KEY, PairingStrings.JOIN_TITLE, PairingStrings.PASTE_ONLY_HINT)) {
                    InstallAndPairContent(pairing, onPasteBlocked = { overlays?.showPasteBlockedHint() }, active = afterFirstFrame)
                }
            }
        }
    }
}

/** The pairing card's section key (its test tag is the section prefix plus this). */
private const val PAIRING_SECTION_KEY = "pairing"
