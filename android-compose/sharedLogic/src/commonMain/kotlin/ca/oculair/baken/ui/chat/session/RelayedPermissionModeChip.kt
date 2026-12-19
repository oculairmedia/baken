package ca.oculair.baken.ui.chat.session

import ca.oculair.baken.data.runtime.PermissionModeRuntime
import ca.oculair.baken.data.runtime.RelayedPermissionModes
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The chip for [runtime] while the connected host offers modes, else null (no chip): synced with
 * the host on open, then following its confirmed mode and other viewers' changes. Re-evaluated on
 * each of [connectionChanges] (the transport's state), since the capability arrives with the host's
 * handshake; the chip names the host [hostNodeId] reports.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun RelayedPermissionModes.chip(
    runtime: AppServerRuntimeScope,
    connectionChanges: Flow<*>,
    hostNodeId: () -> String?,
): Flow<ChatPermissionModeUiState?> =
    connectionChanges.map { supported }.distinctUntilChanged().flatMapLatest { supported ->
        if (!supported) return@flatMapLatest flowOf(null)
        channelFlow {
            launch { sync(runtime) }
            observe(runtime).collect { send(it.toUiState(runtime = PermissionModeRuntime.Host(hostNodeId()))) }
        }
    }
