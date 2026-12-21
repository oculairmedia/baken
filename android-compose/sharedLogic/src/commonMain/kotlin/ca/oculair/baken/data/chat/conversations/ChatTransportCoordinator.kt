package ca.oculair.baken.data.chat.conversations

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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Keep the transport chip and session error on the same reconnect timeline. */
class ChatTransportCoordinator(
    private val scope: CoroutineScope,
    private val wsChatBridge: WsChatBridge,
    private val uiState: MutableStateFlow<ChatUiState>,
    private val updateSessionState: (reducer: (ChatSessionState) -> ChatSessionState) -> Unit,
    private val onReconnected: () -> Unit,
    foreground: Flow<Boolean>,
    liveReply: Flow<Boolean>,
) {
    private val recoveryAllowed = combine(foreground, liveReply) { visible, leased -> visible || leased }
    private var canRecover = false
    private var pendingCode: Int? = null
    private var grace: Job? = null
    private var reported: Notice? = null

    /** Observe transport and recovery eligibility once for the lifetime of the chat scope. */
    fun startObserving() {
        scope.launch {
            recoveryAllowed.distinctUntilChanged().collect { allowed ->
                canRecover = allowed
                if (allowed) pendingCode?.let { startGrace(it) } else cancelGrace()
            }
        }
        scope.launch {
            var sawDisconnect = false
            wsChatBridge.state.collect { state ->
                when (state) {
                    is ChannelTransportState.Connected -> {
                        reported?.let { updateSessionState(it::clear) }
                        resetOutage()
                        show(ChatTransport.WsConnected(state.a2uiEnabled, state.a2uiCatalog))
                        if (sawDisconnect) onReconnected()
                        sawDisconnect = false
                    }
                    is ChannelTransportState.Disconnected -> {
                        sawDisconnect = !state.isAuthFailure
                        handleDisconnect(state)
                    }
                    is ChannelTransportState.Connecting -> if (pendingCode == null) show(ChatTransport.WsConnecting)
                    ChannelTransportState.Idle -> {
                        resetOutage()
                        show(ChatTransport.WsIdle)
                    }
                }
            }
        }
    }

    private fun cancelGrace() {
        grace?.cancel()
        grace = null
    }

    private fun resetOutage() {
        cancelGrace()
        pendingCode = null
        reported = null
    }

    private fun handleDisconnect(state: ChannelTransportState.Disconnected) {
        when {
            state.isAuthFailure -> report(state.code, state.reason.ifBlank { "Authentication failed" }, "Authentication failed")
            reported != null -> Unit
            !state.willReconnect -> report(state.code, state.reason.ifBlank { "Connection lost" }, "Stream disconnected")
            pendingCode == null -> waitForRecovery(state.code)
        }
    }

    private fun waitForRecovery(code: Int) {
        // Resume needs StreamDisconnected to reconnect even if the OS suspended networking.
        pendingCode = code
        updateSessionState { current ->
            ChatSessionReducer.streamDisconnected(current, current.selectionGeneration, "")
                .copy(errorMessage = null, statusMessage = null)
        }
        if (canRecover) startGrace(code)
    }

    private fun startGrace(code: Int) {
        grace = scope.launch {
            delay(SESSION_RECONNECT_GRACE_MS)
            // The bridge may see Connected even if StateFlow conflates it before collection.
            grace = null
            pendingCode = null
            if (!wsChatBridge.isConnected()) report(code, "Connection lost. Check your network and try again.", null)
        }
    }

    private fun report(code: Int, message: String, status: String?) {
        resetOutage()
        show(ChatTransport.WsDisconnected(code, message))
        updateSessionState { current ->
            reported = Notice(current.selectionGeneration, message, status)
            ChatSessionReducer.streamDisconnected(current, current.selectionGeneration, message).copy(statusMessage = status)
        }
    }

    private data class Notice(val generation: Long, val message: String, val status: String?) {
        fun clear(current: ChatSessionState): ChatSessionState {
            if (current.selectionGeneration != generation) return current
            return current.copy(
                errorMessage = current.errorMessage.takeUnless { it == message },
                statusMessage = current.statusMessage.takeUnless { it == status },
            )
        }
    }

    private fun show(transport: ChatTransport) {
        uiState.update { it.copy(transport = transport) }
    }
}
