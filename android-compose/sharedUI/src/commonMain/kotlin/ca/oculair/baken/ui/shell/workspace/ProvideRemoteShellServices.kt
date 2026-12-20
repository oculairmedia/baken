package ca.oculair.baken.ui.shell.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import ca.oculair.baken.data.node.control.RemotePlacementViewBindings
import ca.oculair.baken.data.node.placement.remote.RemotePlacementViewClient
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.ui.shell.execution.LocalExecutionPickers
import ca.oculair.baken.ui.shell.placement.LocalAgentReplicationSource
import ca.oculair.baken.ui.theme.HighContrastPreference
import ca.oculair.baken.ui.theme.LocalHighContrastPreference

/** Bind local accessibility preferences and the remote host's read-only placement services for a core-less shell. */
@Composable
fun ProvideRemoteShellServices(
    rpc: AdminRpcInvoker,
    contrast: HighContrastPreference,
    content: @Composable () -> Unit,
) {
    val placement = remember(rpc) { RemotePlacementViewBindings(RemotePlacementViewClient(rpc)) }
    CompositionLocalProvider(
        LocalHighContrastPreference provides contrast,
        LocalAgentReplicationSource provides placement.replicationSource,
        LocalExecutionPickers provides placement.executionPickers,
        content = content,
    )
}
