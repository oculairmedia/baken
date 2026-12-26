package ca.oculair.baken.ui.agenteditor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.avatar.core.model.MascotIdentity
import ca.oculair.baken.data.agenteditor.AgentCreated
import ca.oculair.baken.data.agenteditor.AgentEditorActions
import ca.oculair.baken.data.agenteditor.AgentEditorCwdDefaults
import ca.oculair.baken.data.agenteditor.AgentEditorLinks
import ca.oculair.baken.data.agenteditor.AgentEditorOpeners
import ca.oculair.baken.data.agenteditor.AgentEditorSections
import ca.oculair.baken.data.agenteditor.AgentEditorState
import ca.oculair.baken.data.agenteditor.errorNote
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.ui.runtime.LocalAgentDefaults
import ca.oculair.baken.data.settings.SettingsAction
import ca.oculair.baken.data.settings.SettingsRow
import ca.oculair.baken.data.settings.SettingsSectionModel
import ca.oculair.baken.data.settings.SettingsStatus
import ca.oculair.baken.data.settings.SettingsTone
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.ui.mascot.MascotAvatar
import ca.oculair.baken.ui.mascot.MascotLoading
import ca.oculair.baken.ui.mascot.MascotShapeGlyph
import ca.oculair.baken.ui.settings.SettingsLayout
import ca.oculair.baken.ui.settings.SettingsModelSection
import ca.oculair.baken.ui.shell.header.HeaderAction
import ca.oculair.baken.ui.shell.header.HeaderControls
import ca.oculair.baken.ui.shell.header.HeaderNav
import ca.oculair.baken.ui.shell.header.HeaderTitle
import ca.oculair.baken.ui.shell.header.ShellHeader
import ca.oculair.baken.ui.shell.scaffold.LettaPageScaffold
import ca.oculair.baken.ui.theme.LettaDimens

/** Test handles of the agent editor page. */
internal object AgentEditorPageTags {
    const val PAGE = "agent-editor-page"
    const val SAVE = "agent-editor-save"
    const val LOADING = "agent-editor-loading"
    const val HERO = "agent-editor-hero"
    const val MASCOT_PANE = "agent-editor-mascot-pane"
    const val TOOLS_PANE = "agent-editor-tools-pane"
    const val PANEL_PANE = "agent-editor-panel-pane"
}

/**
 * The platform-bound panels the editor opens in a pane: the shared Dreaming panel and the agent's
 * secrets vault, each bound by its host to that host's services. Null leaves the row out.
 */
class AgentEditorPanels(
    val dreaming: (@Composable () -> Unit)? = null,
    val secrets: (@Composable () -> Unit)? = null,
)

/**
 * How a host wires the page: where Back, a save and a delete go, the agent's other pages, its
 * panels, the device store the mascot is cached in, and who else hears a mascot pick (the desktop's
 * orbs). [embedded] drops the page's own header where the host frames it (the desktop side pane).
 */
class AgentEditorPageOptions(
    val onBack: (() -> Unit)? = null,
    val onSaved: (AgentCreated) -> Unit = {},
    val onDeleted: () -> Unit = {},
    val links: AgentEditorLinks = AgentEditorLinks(),
    val panels: AgentEditorPanels = AgentEditorPanels(),
    val settings: SecureSettingsStore = NoSettingsStore,
    val onIdentityChange: (agentId: String, identity: MascotIdentity) -> Unit = { _, _ -> },
    val embedded: Boolean = false,
)

/** The panes the page opens. */
internal enum class AgentEditorPane { Mascot, Model, Tools, Dreaming, Secrets }

/**
 *  (hard cut S15): the one agent editor of every client, for an existing agent
 * and for a new one, drawn through ShellPage's AgentEditor destination. Sections are the Settings
 * page's rows (SettingsModelSection over [AgentEditorSections]); the model and tool pickers are the
 * shared LettaPicker, the mascot the shared MascotPicker, all in LettaPanes. The page owns its insets
 * through [LettaPageScaffold] (edge to edge on Android) and waits as the agent (MascotLoading).
 */
@Composable
internal fun AgentEditorPage(
    state: AgentEditorState,
    actions: AgentEditorActions,
    options: AgentEditorPageOptions = AgentEditorPageOptions(),
    modifier: Modifier = Modifier,
) {
    var pane by remember { mutableStateOf<AgentEditorPane?>(null) }
    val identity = rememberAgentEditorIdentity(state, actions, options)
    LettaPageScaffold(
        modifier = modifier.testTag(AgentEditorPageTags.PAGE),
        containerColor = MaterialTheme.colorScheme.background,
        header = { if (!options.embedded) AgentEditorHeader(state, actions, options) },
    ) { insets ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(insets)) {
            val layout = SettingsLayout.of(maxWidth)
            when {
                state.loading && state.agent == null -> AgentEditorLoading(state.agentId)
                state.loadError != null && state.agent == null -> AgentEditorLoadFailed(state.loadError.orEmpty(), actions::retry)
                else -> AgentEditorBody(AgentEditorBodyInputs(state, actions, options, identity, layout)) { pane = it }
            }
        }
    }
    pane?.let { open -> AgentEditorPaneHost(open, AgentEditorPaneInputs(state, actions, options, identity)) { pane = null } }
}

@Composable
private fun AgentEditorHeader(state: AgentEditorState, actions: AgentEditorActions, options: AgentEditorPageOptions) {
    ShellHeader(
        title = HeaderTitle.Text(if (state.creating) "New agent" else "Edit agent"),
        controls = HeaderControls(
            nav = options.onBack?.let { HeaderNav.Back(it) } ?: HeaderNav.None,
            actions = listOf(HeaderAction.Custom { AgentEditorSaveButton(state, actions, options) }),
        ),
    )
}

@Composable
internal fun AgentEditorSaveButton(state: AgentEditorState, actions: AgentEditorActions, options: AgentEditorPageOptions) {
    val label = when {
        state.saving -> "Saving…"
        state.creating -> "Create"
        else -> "Save"
    }
    TextButton(
        onClick = { actions.save(options.onSaved) },
        enabled = state.canSave,
        modifier = Modifier.testTag(AgentEditorPageTags.SAVE),
    ) { Text(label) }
}

@Composable
private fun AgentEditorLoading(agentId: String?) {
    Box(Modifier.fillMaxSize().testTag(AgentEditorPageTags.LOADING), contentAlignment = Alignment.Center) {
        MascotLoading(agentId)
    }
}

@Composable
private fun AgentEditorLoadFailed(message: String, onRetry: () -> Unit) {
    val section = SettingsSectionModel(
        key = "agent-load-failed",
        title = "Could not open the agent",
        rows = listOf(
            SettingsRow.Note("load-error", SettingsStatus(message, SettingsTone.Error)),
            SettingsRow.Actions("load-actions", listOf(SettingsAction("retry", "Try again", primary = true) { onRetry() })),
        ),
    )
    Box(Modifier.fillMaxWidth().padding(LettaDimens.Space.lg), contentAlignment = Alignment.TopCenter) {
        SettingsModelSection(section, Modifier.widthIn(max = LettaDimens.Pane.settingsColumnMaxWidth))
    }
}

/** What the scrolling body draws from. */
private class AgentEditorBodyInputs(
    val state: AgentEditorState,
    val actions: AgentEditorActions,
    val options: AgentEditorPageOptions,
    val identity: AgentEditorIdentity,
    val layout: SettingsLayout,
)

@Composable
private fun AgentEditorBody(inputs: AgentEditorBodyInputs, onOpen: (AgentEditorPane) -> Unit) {
    val cwdDefaults = rememberAgentEditorCwd(inputs)
    val sections = AgentEditorSections(
        inputs.state,
        inputs.actions,
        inputs.openers(onOpen),
        cwdDefaults,
    ).build()
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = inputs.layout.columnMaxWidth)
                .fillMaxWidth()
                .padding(horizontal = inputs.layout.gutter, vertical = LettaDimens.Space.lg),
            verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
        ) {
            AgentEditorHero(inputs, onOpen)
            if (inputs.state.loading) {
                SettingsModelSection(
                    SettingsSectionModel(
                        key = "agent-refresh",
                        title = "Refreshing agent",
                        rows = listOf(SettingsRow.Note("refreshing", SettingsStatus("Loading the latest settings before saving…"))),
                    ),
                )
            }
            inputs.state.loadError?.let { AgentEditorLoadFailed(it, inputs.actions::retry) }
            inputs.state.errorNote()?.let { note ->
                SettingsModelSection(SettingsSectionModel("agent-error", "Something went wrong", listOf(note)))
            }
            sections.forEach { SettingsModelSection(it) }
        }
    }
}

private fun AgentEditorBodyInputs.openers(
    onOpen: (AgentEditorPane) -> Unit,
) = AgentEditorOpeners(
    mascotLabel = identity.current.label,
    onMascot = { onOpen(AgentEditorPane.Mascot) },
    onModel = { onOpen(AgentEditorPane.Model) },
    onTools = { onOpen(AgentEditorPane.Tools) },
    onDeleted = options.onDeleted,
    links = options.links.copy(
        dreaming = options.panels.dreaming?.let { { onOpen(AgentEditorPane.Dreaming) } },
        secrets = options.panels.secrets?.let { { onOpen(AgentEditorPane.Secrets) } },
    ),
)

/**
 * An existing agent's saved default cwd, from the host's one
 * [LocalAgentDefaults] (the store its turn engine reads). A host that binds none shows no row.
 */
@Composable
private fun rememberAgentEditorCwd(inputs: AgentEditorBodyInputs): AgentEditorCwdDefaults? {
    val repo = LocalAgentDefaults.current ?: return null
    val entries by repo.entries.collectAsState()
    val agentId = inputs.state.agentId?.takeIf { !inputs.state.creating } ?: return null
    return AgentEditorCwdDefaults(
        path = entries[agentId]?.cwd.orEmpty(),
        onChange = { repo.setCwd(AgentId(agentId), it) },
    )
}

/** A live appearance preview, and Save when the surrounding host owns the header. */
@Composable
private fun AgentEditorHero(inputs: AgentEditorBodyInputs, onOpen: (AgentEditorPane) -> Unit) {
    val identity = inputs.identity.current
    Row(
        modifier = Modifier.fillMaxWidth().testTag(AgentEditorPageTags.HERO),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.lg),
    ) {
        MascotAvatar(
            agentId = inputs.state.agentId,
            size = HeroSize,
            cornerRadius = HeroSize / 2,
            onClick = { onOpen(AgentEditorPane.Mascot) },
            fallback = { MascotShapeGlyph(identity.shape, identity.argb, HeroSize) },
        )
        if (inputs.options.embedded) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                AgentEditorSaveButton(inputs.state, inputs.actions, inputs.options)
            }
        }
    }
}

private val HeroSize = LettaDimens.Orb.lg
