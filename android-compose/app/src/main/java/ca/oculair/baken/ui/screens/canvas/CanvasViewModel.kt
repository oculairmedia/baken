package ca.oculair.baken.ui.screens.canvas

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ca.oculair.baken.data.canvas.CanvasPresenceTransport
import ca.oculair.baken.data.canvas.library.CanvasBoardSessions
import ca.oculair.baken.data.canvas.library.CanvasPage
import ca.oculair.baken.data.canvas.library.CanvasPageHold
import ca.oculair.baken.data.canvas.library.CanvasPageState
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.plugin.view.PluginViewsModel
import ca.oculair.baken.data.storage.AssetStore
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerRegistry
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** Binds the shared page lifecycle to a navigation destination's Android ViewModel scope. */
@HiltViewModel
class CanvasViewModel @Inject constructor(
    /** The host's presence transport. */
    val presenceTransport: CanvasPresenceTransport,
    /** Assets shared with the relay. */
    val assets: AssetStore,
    /** Enabled plugin view services. */
    val pluginViews: PluginViewsModel,
    /** Trusted notebook document viewers. */
    val viewers: CanvasDocumentViewerRegistry,
    owner: AndroidCanvasBoards,
) : ViewModel(), CanvasPage {
    private val page = CanvasPageHold(owner, viewModelScope)
    override val state get() = page.state
    override fun open(canvasId: CanvasId?, conversationId: ConversationId?, agentId: AgentId?) =
        page.open(canvasId, conversationId, agentId)
    override fun retry() = page.retry()
    override fun stateFor(boards: CanvasBoardSessions, observed: CanvasPageState) = page.stateFor(boards, observed)
    override fun close() = page.close()
    override fun onCleared() { close(); super.onCleared() }
}
