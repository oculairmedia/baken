package ca.oculair.baken.ui.shell.execution

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import ca.oculair.baken.data.node.control.remote.PairedExecution
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.ui.shell.placement.LocalAgentReplicationSource
import kotlinx.coroutines.flow.flowOf

/** Select the paired connection for remote execution, leaving local core bindings intact in local mode. */
@Composable
fun ProvidePairedExecution(
    remote: IChannelTransport?,
    vararg values: ProvidedValue<*>,
    confirmations: ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession? = null,
    content: @Composable () -> Unit,
) {
    val scope = androidx.compose.runtime.key(remote) { rememberCoroutineScope() }
    val pickers = LocalExecutionPickers.current
    val replication = LocalAgentReplicationSource.current
    val binding = remember(remote, pickers, replication, confirmations) {
        PairedExecution(scope, flowOf(remote), pickers, replication, confirmations)
    }
    CompositionLocalProvider(
        LocalExecutionPickers provides binding.pickers,
        LocalAgentReplicationSource provides binding.replication,
        *values,
        content = content,
    )
}
