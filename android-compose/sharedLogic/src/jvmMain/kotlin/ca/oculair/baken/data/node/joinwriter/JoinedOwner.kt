package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.carrier.iroh.dialIrohDeviceJoin
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface JoinedOwnerRuntime {
    suspend fun start(scope: CoroutineScope, device: JoiningDevice)
    fun active()
    fun disconnected()
    suspend fun close()
}

internal class JoinedOwner private constructor(
    private val root: JoinedRoot,
    private val server: JoinedServer,
    private val store: JoinedOwnerStore,
    private val device: JoiningDevice,
) {
    val fingerprints get() = device.pins
    @Volatile var outcome: String? = null
        private set
    private val lifecycle = Mutex()
    private var connection: Job? = null
    private var runtime: JoinedOwnerRuntime? = null
    private var closed = false

    suspend fun start(scope: CoroutineScope, node: File, entry: File, bindings: CoreNodeRuntimeBindings, library: File) {
        val desktop = JoinedBundle.fromInstallation(root, node, entry).desktop(server.coreAddress)
        startWith(scope, DesktopRuntime(desktop, bindings, library), JoinedDial { protocol, exchange ->
            val key = device.shellKey()
            try {
                dialIrohDeviceJoin(key, server.ticket, protocol, exchange)
            } finally {
                key.fill(0)
            }
        })
    }

    internal suspend fun startWith(scope: CoroutineScope, desktop: JoinedOwnerRuntime, dial: JoinedDial) = lifecycle.withLock {
        check(!closed && connection == null)
        runtime = desktop
        connection = scope.launch { runConnection(scope, desktop, dial) }
    }

    private suspend fun runConnection(scope: CoroutineScope, desktop: JoinedOwnerRuntime, dial: JoinedDial) {
        var started = false
        val joined = JoinedConnection(device, server.pins.shell, dial, store::nextProtocol)
        outcome = runCatching {
            joined.run(prepare = {
                if (!started) {
                    device.committed(root.path.resolve("device").toFile())
                    desktop.start(scope, device)
                    started = true
                }
            }, onActive = desktop::active, onClose = { if (started) desktop.disconnected() })
        }.getOrElse { error ->
            if (error !is Exception || error is CancellationException) throw error
            "LOCAL_FAILURE"
        }
    }

    suspend fun close(): Unit = withContext(NonCancellable) {
        lifecycle.withLock {
            if (closed) return@withLock
            try {
                connection?.cancelAndJoin()
            } finally {
                // A failed writer shutdown must not hand out its exclusive root to a new owner.
                runtime?.close()
                root.close()
                closed = true
            }
        }
    }

    companion object {
        fun open(home: Path, server: JoinedServer? = null): JoinedOwner {
            server?.validate()
            val create = Files.notExists(home.resolve(".baken-joined"))
            check(!create || server != null) { "Joined server configuration required" }
            val root = JoinedRoot.open(home, create = create)
            return runCatching {
                val store = JoinedOwnerStore(root)
                val (saved, device) = store.open(server)
                JoinedOwner(root, saved, store, device)
            }.getOrElse { error ->
                root.close()
                if (error !is Exception) throw error
                error("Cannot open joined identity; verify saved server configuration and identity files")
            }
        }
    }
}

private class DesktopRuntime(
    private val desktop: JoinedDesktop,
    private val bindings: CoreNodeRuntimeBindings,
    private val library: File,
) : JoinedOwnerRuntime {
    override suspend fun start(scope: CoroutineScope, device: JoiningDevice) {
        desktop.start(scope, device, bindings, library)
    }

    override fun active() = desktop.onActive()
    override fun disconnected() = desktop.onClose()
    override suspend fun close() = desktop.close(releaseRoot = false)
}
