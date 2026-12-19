package ca.oculair.baken.desktop.canvas

import ca.oculair.baken.data.canvas.CanvasConversationOptions
import ca.oculair.baken.data.canvas.CanvasOpLog
import ca.oculair.baken.data.canvas.NotebookCanvasDocumentStore
import ca.oculair.baken.data.canvas.NotebookLocalStore
import ca.oculair.baken.desktop.data.defaultDesktopStateDirectory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import ca.oculair.baken.data.canvas.CanvasPresenceTransport
import ca.oculair.baken.data.canvas.CanvasRelayClient
import ca.oculair.baken.data.canvas.CanvasSyncTransport
import ca.oculair.baken.data.canvas.FileCanvasDeliveryStore
import ca.oculair.baken.data.canvas.FileCanvasOpLog
import ca.oculair.baken.data.canvas.storedBoardsRelayClient
import ca.oculair.baken.data.transport.iroh.IrohCanvasRelayClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The desktop's canvas transport, op log and delivery record, shared by every canvas session in
 * the process.
 *
 * Sessions in this process (windows, panes, chat canvases) share edits and cursors directly. With
 * an Iroh host (see `DesktopIrohBindings`), [client] carries them to the host, which relays them to
 * every other app on it; queued edits survive restarts in `~/.baken/canvas/delivery.json`.
 */
internal object DesktopNotebookCanvasStore {
    private val directory: Path = defaultDesktopStateDirectory().resolve("notebooks").resolve("documents")
    /** This installation's stable peer identity: the notebook replica's, and the board cursor's. */
    val peerId: String by lazy {
        Files.createDirectories(directory)
        val peerFile = directory.parent.resolve("peer-id")
        val id = try {
            Files.writeString(peerFile, UUID.randomUUID().toString(), StandardOpenOption.CREATE_NEW)
            Files.readString(peerFile).trim()
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            Files.readString(peerFile).trim()
        }
        require(id.isNotBlank()) { "Empty desktop notebook peer ID" }
        id
    }
    /**
     * Opened on its own thread whoever asks first: automerge's native loader needs more stack than
     * a UI thread has, and the first composition then only waits for the load startup began.
     */
    private const val LOAD_STACK_BYTES = 32L shl 20
    private val notebookLoad = java.util.concurrent.FutureTask { NotebookLocalStore(directory, peerId) }
    val notebooks: NotebookLocalStore by lazy {
        Thread(null, notebookLoad, "notebook-store-load", LOAD_STACK_BYTES).apply { isDaemon = true }.start()
        notebookLoad.get()
    }
    val documents: NotebookCanvasDocumentStore by lazy { NotebookCanvasDocumentStore(notebooks) }
}

object DesktopCanvasHostSync {
    val opLog: CanvasOpLog = FileCanvasOpLog()

    /**
     * Where the desktop's canvases keep their images (and any other large things put on a board),
     * in `~/.baken/canvas/assets`. One store for the boards and the relay: the image a board places
     * is the one sent to the host, and one fetched from the host is the one the board draws.
     */
    val assets: ca.oculair.baken.data.storage.AssetStore = ca.oculair.baken.data.storage.FileAssetStore(
        DesktopCanvasDocumentStore.defaultRootDirectory().resolve("assets").toFile(),
    )

    val relay: CanvasRelayClient = DesktopNotebookCanvasStore.documents.storedBoardsRelayClient(
        opLog = opLog,
        delivery = FileCanvasDeliveryStore(DesktopCanvasDocumentStore.defaultRootDirectory().resolve("delivery.json").toFile()),
        assets = assets,
    )

    @Suppress("NoDetachedCoroutineLifecycle") // Lives as long as the desktop process, like the op log.
    val client: IrohCanvasRelayClient = IrohCanvasRelayClient(CoroutineScope(SupervisorJob() + Dispatchers.IO), relay)

    val syncTransport: CanvasSyncTransport get() = relay
    val presenceTransport: CanvasPresenceTransport get() = relay

    /** The op log and transport every board the desktop opens or creates uses. */
    val options: CanvasConversationOptions get() = CanvasConversationOptions(opLog = opLog, syncTransport = syncTransport)

    /** The board cursor's peer ID, shared with this installation's notebook replica. */
    val localPeerId: String get() = DesktopNotebookCanvasStore.peerId

    /** The name peers see beside this user's cursor: the signed-in operating-system account. */
    val localPeerName: String? get() = System.getProperty("user.name")?.takeIf { it.isNotBlank() }
}
