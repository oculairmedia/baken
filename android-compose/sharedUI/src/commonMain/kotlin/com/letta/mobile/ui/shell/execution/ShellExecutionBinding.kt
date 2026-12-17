package com.letta.mobile.ui.shell.execution

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.control.ExecutionPicker
import com.letta.mobile.data.node.control.ExecutionPickerFactory
import com.letta.mobile.data.node.control.ExecutionPickerSource
import com.letta.mobile.data.shell.layout.ShellLayoutConfigStore
import com.letta.mobile.data.shell.layout.edit.ExecutionPlacement
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.shell_execution_not_shown
import com.letta.mobile.sharedui.resources.shell_execution_side_lane_full
import com.letta.mobile.ui.shell.sideview.rememberSideViewRefusalNotice
import com.letta.mobile.ui.shell.sideview.rememberSideViewToggle
import com.letta.mobile.ui.shell.sideview.sideLaneSlots
import com.letta.mobile.ui.shell.sidebar.LocalExecutionToggle
import org.jetbrains.compose.resources.stringResource

/**
 * Where a host's execution pickers come from. Null (the default) is a host without a core node (the browser): its
 * execution modules show as unavailable and the agent menu offers no way to open one.
 */
val LocalExecutionPickers = staticCompositionLocalOf<ExecutionPickerSource?> { null }

/**
 * Binds the open [agent]'s execution picker from the host's [LocalExecutionPickers] for [content], and the
 * person's way to show or hide the module over this workspace's layout [store]. The picker lives while the agent is
 * open and the host runs a core node; with none, [content] sees no picker and the agent menu offers no toggle. A host
 * that bound no source is left as it was, so a picker provided directly (a test's) is not replaced.
 */
@Composable
internal fun ProvideShellExecution(agent: AgentId?, store: ShellLayoutConfigStore?, content: @Composable () -> Unit) {
    val source = LocalExecutionPickers.current
    if (source == null) {
        content()
        return
    }
    val factory by remember(source) { source.factories }.collectAsState(initial = null)
    val picker = rememberAgentPicker(factory, agent)
    val full = stringResource(Res.string.shell_execution_side_lane_full, sideLaneSlots())
    val tell = rememberSideViewRefusalNotice(full, stringResource(Res.string.shell_execution_not_shown), EXECUTION_REFUSAL_KEY)
    val toggle = rememberSideViewToggle(store, ExecutionPlacement, tell).takeIf { picker != null }
    CompositionLocalProvider(LocalShellExecution provides picker, LocalExecutionToggle provides toggle, content = content)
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
