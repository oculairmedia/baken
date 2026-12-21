package ca.oculair.baken.ui.shell.execution

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import ca.oculair.baken.data.chat.branch.ConversationHolderSource
import ca.oculair.baken.ui.chat.surface.LocalChatHolder
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.ExecutionPicker
import ca.oculair.baken.data.node.control.ExecutionPickerFactory
import ca.oculair.baken.data.node.control.ExecutionPickerSource
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.shell.layout.edit.ExecutionPlacement
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.shell_execution_not_shown
import ca.oculair.baken.sharedui.resources.shell_execution_side_lane_full
import ca.oculair.baken.ui.shell.sideview.rememberSideViewRefusalNotice
import ca.oculair.baken.ui.shell.sideview.rememberSideViewToggle
import ca.oculair.baken.ui.shell.sideview.sideLaneSlots
import ca.oculair.baken.ui.shell.sidebar.LocalExecutionToggle
import kotlinx.coroutines.flow.flowOf
import org.jetbrains.compose.resources.stringResource

/**
 * Where a host's execution pickers come from. Null (the default) is a host without a core node (the browser): its
 * execution modules show as unavailable and the agent menu offers no way to open one.
 */
val LocalExecutionPickers = staticCompositionLocalOf<ExecutionPickerSource?> { null }

/**
 * Binds the open [agent]'s execution picker from the host's [LocalExecutionPickers] for [content], and the
 * person's way to show or hide the module over this workspace's layout [store]. The picker lives while the agent is
 * open and the host runs a core node; with none, [content] sees no picker and the agent menu offers no way in, while a
 * view the layout already shows keeps its close. A host that bound no source is left as it was, so a picker provided
 * directly (a test's) is not replaced.
 */
@Composable
internal fun ProvideShellExecution(agent: AgentId?, store: ShellLayoutConfigStore?, compact: Boolean, content: @Composable () -> Unit) {
    val source = LocalExecutionPickers.current
    val factory by remember(source) { source?.factories ?: flowOf(null) }.collectAsState(initial = null)
    val built = rememberAgentPicker(factory, agent)
    // A host that bound no source is left as it was, so a picker provided directly is not replaced.
    val picker = if (source == null) LocalShellExecution.current else built
    val full = stringResource(Res.string.shell_execution_side_lane_full, sideLaneSlots())
    val tell = rememberSideViewRefusalNotice(full, stringResource(Res.string.shell_execution_not_shown), EXECUTION_REFUSAL_KEY)
    // The menu offers the way in only where a picker exists, but a view the layout already shows stays dismissible
    // without one (the core stopped while it was shown, or an agent placed it where no node runs).
    val toggle = rememberSideViewToggle(store, ExecutionPlacement, compact, tell)?.takeIf { picker != null || it.shown }
    CompositionLocalProvider(
        LocalShellExecution provides picker,
        LocalAgentProfileActions provides if (source == null) LocalAgentProfileActions.current else picker?.profileActions,
        LocalExecutionToggle provides toggle,
        LocalChatHolder provides (factory as? ConversationHolderSource),
        content = content,
    )
}

private const val EXECUTION_REFUSAL_KEY = "shell-execution-refused"

/**
 * The picker of [agent] over [factory], stopped when either changes or the composition ends; null with either missing.
 * Its work runs in a scope the composition owns for exactly this pair.
 */
@Composable
private fun rememberAgentPicker(factory: ExecutionPickerFactory?, agent: AgentId?): ExecutionPicker? = key(factory, agent) {
    val scope = rememberCoroutineScope()
    remember(scope) { if (factory == null || agent == null) null else factory.create(agent, scope) }
}
