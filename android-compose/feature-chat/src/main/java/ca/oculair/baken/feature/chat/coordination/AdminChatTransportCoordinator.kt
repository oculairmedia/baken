package ca.oculair.baken.feature.chat.coordination

import ca.oculair.baken.data.chat.runtime.ChatSessionReducer
import ca.oculair.baken.data.chat.runtime.ChatSessionState
import ca.oculair.baken.data.runtime.SESSION_RECONNECT_GRACE_MS
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.WsChatBridge
import ca.oculair.baken.ui.chat.render.ChatTransport
import ca.oculair.baken.ui.chat.render.ChatUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Keep the transport chip and session error on the same reconnect timeline. */
internal class AdminChatTransportCoordinator(
    private val scope: CoroutineScope,
    private val wsChatBridge: WsChatBridge,
    private val uiState: MutableStateFlow<ChatUiState>,
    private val updateSessionState: ((reducer: (ChatSessionState) -> ChatSessionState) -> Unit)? = null,
    private val onReconnected: (() -> Unit)? = null,
) {
    fun startObserving() {
        scope.launch {
            var sawDisconnect = false
            // Keep even a completed job until recovery: repeated attempts are one outage.
            var grace: Job? = null
            wsChatBridge.state.collect { state ->
                when (state) {
                    is ChannelTransportState.Connected -> {
                        grace?.cancel()
                        grace = null
                        show(ChatTransport.WsConnected(state.a2uiEnabled, state.a2uiCatalog))
                        if (sawDisconnect) onReconnected?.invoke()
                        sawDisconnect = false
                    }
                    is ChannelTransportState.Disconnected -> {
                        sawDisconnect = !state.isAuthFailure
                        grace = handleDisconnect(state, grace)
                    }
                    is ChannelTransportState.Connecting -> if (grace == null) show(ChatTransport.WsConnecting)
                    ChannelTransportState.Idle -> {
                        grace?.cancel()
                        grace = null
                        show(ChatTransport.WsIdle)
                    }
                }
            }
        }
    }

    private fun CoroutineScope.handleDisconnect(state: ChannelTransportState.Disconnected, grace: Job?): Job? =
        when {
            state.isAuthFailure -> {
                grace?.cancel()
                report(state.code, state.reason.ifBlank { "Authentication failed" }, "Authentication failed")
                null
            }
            grace != null -> grace
            state.willReconnect -> waitForRecovery(state.code)
            else -> {
                report(state.code, state.reason.ifBlank { "Connection lost" }, "Stream disconnected")
                null
            }
        }

    private fun CoroutineScope.waitForRecovery(code: Int): Job {
        // Resume recovery reads StreamDisconnected immediately, even while presentation is quiet.
        updateSessionState?.invoke { current ->
            ChatSessionReducer.streamDisconnected(current, current.selectionGeneration, "")
                .copy(errorMessage = null, statusMessage = null)
        }
        return launch {
            delay(SESSION_RECONNECT_GRACE_MS)
            if (!wsChatBridge.isConnected()) report(code, "Connection lost. Check your network and try again.", null)
        }
    }

    private fun report(code: Int, message: String, status: String?) {
        show(ChatTransport.WsDisconnected(code, message))
        updateSessionState?.invoke { current ->
            ChatSessionReducer.streamDisconnected(current, current.selectionGeneration, message).copy(statusMessage = status)
        }
    }

    private fun show(transport: ChatTransport) {
        uiState.update { it.copy(transport = transport) }
    }
}
