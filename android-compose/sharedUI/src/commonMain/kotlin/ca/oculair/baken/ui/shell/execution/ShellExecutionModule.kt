package ca.oculair.baken.ui.shell.execution

import ca.oculair.baken.sharedui.resources.shell_execution_empty
import ca.oculair.baken.sharedui.resources.shell_execution_removed
import ca.oculair.baken.sharedui.resources.shell_execution_unavailable
import ca.oculair.baken.sharedui.resources.shell_execution_ineligible
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import ca.oculair.baken.ui.scroll.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import ca.oculair.baken.ui.chat.placement.LocalChatExecution
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import ca.oculair.baken.data.node.control.ExecutionAction
import ca.oculair.baken.data.node.control.ExecutionBlock
import ca.oculair.baken.data.node.control.ExecutionPicker
import ca.oculair.baken.data.node.control.ExecutionPickerState
import ca.oculair.baken.data.node.control.ExecutionTarget
import ca.oculair.baken.data.node.control.profile.AgentProfileAssigner
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.shell_execution_close_view
import ca.oculair.baken.sharedui.resources.shell_execution_here
import ca.oculair.baken.sharedui.resources.shell_execution_this_device
import ca.oculair.baken.sharedui.resources.shell_execution_move
import ca.oculair.baken.sharedui.resources.shell_execution_moving
import ca.oculair.baken.ui.components.foundation.LettaBusyBar
import ca.oculair.baken.ui.components.foundation.LettaInlineNotice
import ca.oculair.baken.ui.components.foundation.LettaNestedCard
import ca.oculair.baken.ui.components.foundation.LettaNotice
import ca.oculair.baken.ui.components.foundation.LettaNoticeAction
import ca.oculair.baken.ui.components.foundation.LettaStatusLabel
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.shell.modules.UnavailableModule
import ca.oculair.baken.ui.shell.sidebar.LocalExecutionToggle
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaPanelTone
import ca.oculair.baken.ui.theme.tokens.LettaStatusTone
import org.jetbrains.compose.resources.stringResource

/** Test tags of the execution picker module. */
internal object ExecutionPickerTags {
    const val MODULE = "shell-execution-module"
    const val LOADING = "shell-execution-loading"
    const val CLOSE = "shell-execution-close"
    const val RETRY = "shell-execution-retry"
    const val NOTICE = "shell-execution-notice"
    const val TARGET_PREFIX = "shell-execution-target-"
    const val STATUS_PREFIX = "shell-execution-status-"
    const val REASON_PREFIX = "shell-execution-reason-"

    /** The tag of [action] on the target [node]. */
    fun action(node: CoreNodeId, action: ExecutionAction): String = "shell-execution-action-${action.name}-${node.hex}"

    /** The tag of the "Use a profile for this agent" action on a `missing_profiles` refusal row for [node]. */
    fun useProfile(node: CoreNodeId): String = "shell-execution-use-profile-${node.hex}"
}

/**
 * Where an execution picker placed anywhere in the shell reads where the open agent can run: the picker the host
 * builds over its core node's roster and placement flows. Null (the default) is a host without a core node or without
 * an open agent, whose execution modules show as unavailable.
 */
internal val LocalShellExecution = staticCompositionLocalOf<ExecutionPicker?> { null }

/**
 * Where the open agent runs, as a shell module at whatever size its place gives it: this device and the constellation's
 * nodes from [LocalShellExecution], each with one status and at most one action. A host without a
 * picker shows the shell's unavailable module.
 */
@Composable
internal fun ShellExecutionModule(modifier: Modifier) {
    val picker = LocalShellExecution.current
    // Over a phone's page the module has no menu beside it, so it carries its own way back, picker or not.
    val close = LocalExecutionToggle.current?.takeIf { it.shown }?.toggle
    if (picker == null) {
        Box(modifier) {
            UnavailableModule(Modifier.fillMaxSize())
            close?.let { CloseButton(it, Modifier.align(Alignment.TopEnd)) }
        }
        return
    }
    val state by picker.state.collectAsState()
    if (picker.adoption?.let { AdoptionPrompt(it, state.agent, close, modifier) } == true) return
    val queue = moveHandler(state, picker, close)
    val profileActions = LocalAgentProfileActions.current
    val scope = key(picker, profileActions) { rememberCoroutineScope() }
    val assigner = remember(profileActions, scope) { profileActions?.let { AgentProfileAssigner(it, scope) } }
    val sheetState = assigner?.state?.collectAsState()?.value
    if (sheetState != null && sheetState.open) {
        UseProfileSheet(
            state = sheetState,
            controls = UseProfileSheetControls(
                onSelectExisting = assigner::selectExisting,
                onSetCreating = assigner::setCreating,
                onEditId = { assigner.editCreate(id = it) },
                onEditName = { assigner.editCreate(displayName = it) },
                onEditBinding = { assigner.editCreate(localBinding = it) },
                onCancel = assigner::cancel,
                onConfirm = { assigner.confirm { if (!queue(it)) picker.retryMove(it) } },
            ),
            modifier = modifier.verticalScroll(rememberScrollState()),
        )
        return
    }
    val openProfile: ((ExecutionTarget) -> Unit)? = assigner?.let { active ->
        { target -> active.open(state.agent, target.node, target.name) }
    }
    ExecutionPickerContent(
        state,
        ExecutionPickerControls(
            { node, action -> if (!queue(node)) picker.choose(node, action) },
            picker::retryPlacement, close, openProfile,
        ),
        modifier,
    )
}

/**
 * What the person can do in the module: [choose] one action on one target, [retry] a failed read of where the agent
 * lives, [close] the view (null where the host offers no way to hide it), and [useProfile] to open the per-agent
 * profile picker when a target refused for `missing_profiles`.
 */
internal class ExecutionPickerControls(
    val choose: (CoreNodeId, ExecutionAction) -> Unit,
    val retry: () -> Unit = {},
    val close: (() -> Unit)? = null,
    val useProfile: ((ExecutionTarget) -> Unit)? = null,
)

/** The picker's body for [state]. */
@Composable
internal fun ExecutionPickerContent(
    state: ExecutionPickerState,
    controls: ExecutionPickerControls,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .verticalScroll(rememberScrollState())
            .padding(LettaDimens.Space.lg)
            .testTag(ExecutionPickerTags.MODULE),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
    ) {
        Header(controls.close)
        Notices(state, controls.retry)
        state.targets.forEach { target -> TargetCard(target, controls.choose, controls.useProfile) }
    }
}

@Composable
internal fun Header(onClose: (() -> Unit)?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            ExecutionCopy.TITLE,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        onClose?.let { close -> CloseButton(close) }
    }
}

@Composable
private fun CloseButton(onClose: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = onClose, modifier = modifier.testTag(ExecutionPickerTags.CLOSE)) {
        Icon(LettaIcons.Close, contentDescription = stringResource(Res.string.shell_execution_close_view))
    }
}

@Composable
private fun Notices(state: ExecutionPickerState, onRetry: () -> Unit) {
    if (state.loading) {
        LettaBusyBar(Modifier.fillMaxWidth().testTag(ExecutionPickerTags.LOADING))
        return
    }
    MovingNotice(state.moving && state.targets.isEmpty())
    FailureNotice(state)
    PlacementNotice(state.placementUnknown, onRetry)
    UnavailableNotice(state.executionUnavailable)
    EmptyNotice(state)
}

@Composable
private fun MovingNotice(moving: Boolean) {
    if (moving) Notice(stringResource(Res.string.shell_execution_moving), LettaPanelTone.Info)
}

@Composable
private fun FailureNotice(state: ExecutionPickerState) {
    if (state.refusal != null && state.targets.any { it.refusal == state.refusal }) return
    state.failure?.let { Notice(state.refusal ?: it.text, LettaPanelTone.Error) }
}

@Composable
private fun PlacementNotice(placementUnknown: Boolean, onRetry: () -> Unit) {
    if (placementUnknown) {
        val retry = LettaNoticeAction(ExecutionCopy.RETRY, onRetry, ExecutionPickerTags.RETRY)
        val notice = LettaNotice(ExecutionCopy.PLACEMENT_UNKNOWN, LettaPanelTone.Warning, contentTag = ExecutionPickerTags.NOTICE)
        LettaInlineNotice(notice, action = retry)
    }
}

@Composable
private fun UnavailableNotice(executionUnavailable: Boolean) {
    if (executionUnavailable) Notice(stringResource(Res.string.shell_execution_unavailable), LettaPanelTone.Warning)
}

@Composable
private fun EmptyNotice(state: ExecutionPickerState) {
    if (state.targets.isNotEmpty() || state.moving) return
    if (state.failure != null) return
    if (state.placementUnknown) return
    if (state.executionUnavailable) return
    Notice(stringResource(Res.string.shell_execution_empty), LettaPanelTone.Neutral)
}

@Composable
private fun Notice(message: String, tone: LettaPanelTone) {
    LettaInlineNotice(LettaNotice(message, tone, contentTag = ExecutionPickerTags.NOTICE))
}

@Composable
private fun TargetCard(
    target: ExecutionTarget,
    onChoose: (CoreNodeId, ExecutionAction) -> Unit,
    onUseProfile: ((ExecutionTarget) -> Unit)? = null,
) {
    LettaNestedCard(Modifier.fillMaxWidth().testTag(ExecutionPickerTags.TARGET_PREFIX + target.node.hex)) {
        Column(Modifier.padding(LettaDimens.Space.md), verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
            val name = if (target.isThisDevice) stringResource(Res.string.shell_execution_this_device, target.name) else target.name
            Text(name, style = MaterialTheme.typography.titleSmall)
            Status(target)
            if (target.available) Actions(target, onChoose, onUseProfile)
        }
    }
}

@Composable
private fun Status(target: ExecutionTarget) {
    val block = target.action(ExecutionAction.MOVE_NOW).blockedBy
    val reason = when (block) {
        null, ExecutionBlock.MOVING, ExecutionBlock.ALREADY_RUNS_HERE -> null
        ExecutionBlock.REVOKED -> stringResource(Res.string.shell_execution_removed)
        ExecutionBlock.MOVE_REFUSED -> when (target.refusalCode) {
            "not_eligible", "target_ineligible" -> stringResource(Res.string.shell_execution_ineligible)
            else -> target.refusal ?: block.text
        }
        else -> block.text
    }
    val (text, tone) = when {
        block == ExecutionBlock.MOVING -> stringResource(Res.string.shell_execution_moving) to LettaStatusTone.Idle
        target.isCurrentExecutor -> stringResource(Res.string.shell_execution_here) to LettaStatusTone.Success
        reason != null -> reason to LettaStatusTone.Warning
        else -> ExecutionCopy.AVAILABLE to LettaStatusTone.Idle
    }
    val tag = if (reason == null) ExecutionPickerTags.STATUS_PREFIX else ExecutionPickerTags.REASON_PREFIX
    val modifier = Modifier.testTag(tag + target.node.hex)
    if (reason == null) {
        LettaStatusLabel(text, tone, modifier)
    } else {
        Text(reason, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Actions(
    target: ExecutionTarget,
    onChoose: (CoreNodeId, ExecutionAction) -> Unit,
    onUseProfile: ((ExecutionTarget) -> Unit)?,
) {
    val move = target.action(ExecutionAction.MOVE_NOW)
    if (move.enabled) {
        FilledTonalButton(
            onClick = { onChoose(target.node, move.action) },
            modifier = Modifier.testTag(ExecutionPickerTags.action(target.node, move.action)),
        ) { Text(stringResource(Res.string.shell_execution_move)) }
    } else if (move.blockedBy == ExecutionBlock.MOVE_REFUSED && target.needsProfile && onUseProfile != null) {
        FilledTonalButton(
            onClick = { onUseProfile(target) },
            modifier = Modifier.testTag(ExecutionPickerTags.useProfile(target.node)),
        ) { Text(ProfileSheetCopy.ACTION_LABEL) }
    }
}

/** The module's own words; the reasons come from [ExecutionBlock]. */
internal object ExecutionCopy {
    const val TITLE = "Where this agent runs"
    const val AVAILABLE = "Available"
    const val PLACEMENT_UNKNOWN = "Can't tell where this agent runs right now."
    const val RETRY = "Try again"
}

@Composable
private fun moveHandler(state: ExecutionPickerState, picker: ExecutionPicker, close: (() -> Unit)?): (CoreNodeId) -> Boolean {
    val moves = LocalChatExecution.current?.moves
    return submit@{ node ->
        val target = state.target(node) ?: return@submit false
        val binding = moves?.binding ?: return@submit false
        if (!binding.submit(node.hex, target.name, moves.edit) { picker.executeMove(node) }) return@submit false
        moves.edit = null
        close?.invoke()
        true
    }
}
