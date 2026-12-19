package ca.oculair.baken.web.storage

import ca.oculair.baken.data.canvas.CanvasRelayAttachment
import ca.oculair.baken.data.canvas.CanvasRelayClient
import ca.oculair.baken.data.canvas.CanvasRelayDial
import ca.oculair.baken.data.canvas.KeyValueCanvasStorage
import ca.oculair.baken.data.chat.display.OpenChatsOnCanvas
import ca.oculair.baken.data.objectverbs.binding.withDevicePins
import ca.oculair.baken.data.storage.KeyValueStore
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.ui.chat.session.ChatDockGeometry
import ca.oculair.baken.ui.chat.surface.LayoutPrefStorage
import ca.oculair.baken.ui.chat.surface.chatDockGeometryStorage
import ca.oculair.baken.ui.shell.workspace.ShellChatBoard
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * The conversation page's board in the browser, synced with edits and cursors through the shared
 * relay (letta-mobile-ckmub.17.9), where the dock's placement is kept, and whether the page opens on
 * the board.
 */
internal class WebChatCanvas(
    val board: ShellChatBoard,
    val dockGeometry: LayoutPrefStorage<ChatDockGeometry>,
    val openOnCanvas: Boolean,
)

/**
 * letta-mobile-ckmub.17.7: the browser's storage, bound to the shared stores. Small preferences go
 * to localStorage ([settings]); boards, their op logs and their delivery record to IndexedDB
 * ([canvases]). Everything above this is the shared code desktop runs over its own files.
 */
internal class WebStorage(
    settings: SecureSettingsStore = LocalStorageSettingsStore(),
    documents: KeyValueStore = IndexedDbKeyValueStore(),
) {
    val settings: SecureSettingsStore = settings.withDevicePins()

    /** The boards and their op log, the stores the shared canvas session and relay take. */
    val canvases: KeyValueCanvasStorage = KeyValueCanvasStorage(documents)

    /**
     * letta-mobile-ckmub.17.9: the shared relay client over [canvases], every board's sync and
     * cursors on this page. It takes no asset store yet: the web has none (letta-mobile-ckmub.17.13),
     * so another app's images show their previews here.
     */
    val canvasRelay: CanvasRelayClient = canvases.relayClient()

    /** The conversation page's board, dock placement and "open on the canvas" choice. */
    fun chatCanvas(): WebChatCanvas = WebChatCanvas(
        board = ShellChatBoard(
            store = canvases.documents,
            opLog = canvases.opLog,
            syncTransport = canvasRelay,
            presence = canvasRelay,
        ),
        dockGeometry = chatDockGeometryStorage(settings),
        openOnCanvas = OpenChatsOnCanvas(settings).enabled.value,
    )

    /**
     * Carries [canvasRelay] to the host while the caller runs: over an Iroh backend ([iroh]) it
     * follows [dials], the live session's way to the relay, through the same attachment desktop
     * uses; on any other backend every board stays on this device, and says so.
     */
    suspend fun followCanvasHost(dials: Flow<CanvasRelayDial?>, iroh: Boolean) = coroutineScope {
        val attachment = CanvasRelayAttachment(this, canvasRelay)
        if (iroh) attachment.attach(dials).join() else attachment.detach()
    }
}
