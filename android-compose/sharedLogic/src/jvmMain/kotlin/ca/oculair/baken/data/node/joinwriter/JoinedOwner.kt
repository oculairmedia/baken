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
    private val status: (String) -> Unit,
) {
    val fingerprints get() = device.pins
    @Volatile var outcome: String? = null
        private set
    private val lifecycle = Mutex()
    private var connection: Job? = null
    private var runtime: JoinedOwnerRuntime? = null
    private var closed = false
    private var closing = false

    internal fun configure(
        gateway: List<String>, profiles: JoinedProfiles?,
    ) {
        require(gateway.size == 2)
        root.installGateway(gateway[0], gateway[1])
        root.updateProfiles(profiles)
        if (profiles == null) status("no model profiles installed")
        val pins = fingerprints
        ca.oculair.baken.data.node.core.device.savePrivate(
            root.path.resolve("fingerprints").toFile(), "shell=${pins.shell}\ncore=${pins.core}\n",
        )
        status("waiting for confirmation")
    }

    /** Set [newOffer] only after reconciling the old offer and confirming a fresh host offer. */
    suspend fun start(
        scope: CoroutineScope,
        node: File,
        entry: File,
        library: File,
        newOffer: Boolean = false,
        holderExecutor: HolderExecutor? = null,
    ): Unit = lifecycle.withLock {
        begin(newOffer) {
            val bundle = local("Runtime refused") { JoinedBundle.fromInstallation(root, node, entry) }
            val desktop = DesktopRuntime(bundle.desktop(server.coreAddress), bundle.bindings(scope), library)
            launchConnection(scope, desktop, JoinedDial { protocol, exchange ->
                val key = local("Joined folder problem") { device.shellKey() }
                try {
                    dialIrohDeviceJoin(key, server.ticket, protocol, exchange)
                } finally {
                    key.fill(0)
                }
            }, {
                val executor = holderExecutor ?: deferredHolderExecutor(desktop::holderExecutor)
                runJoinedHolder(device, server.ticket, server.pins.shell, executor)
            })
        }
    }

    internal suspend fun startWith(
        scope: CoroutineScope,
        desktop: JoinedOwnerRuntime,
        dial: JoinedDial,
        newOffer: Boolean = false,
    ): Unit = lifecycle.withLock {
        begin(newOffer) { launchConnection(scope, desktop, dial) }
    }

    private suspend fun begin(newOffer: Boolean, action: () -> Unit) {
        check(!closing)
        report {
            if (newOffer) {
                local("Joined folder problem") { check(!device.hasCommittedReceipt()) }
                connection?.cancelAndJoin()
            } else {
                check(connection?.isCompleted != false) { "Joined connection already running" }
            }
            local("Runtime refused") { runtime?.close() }
            runtime = null
            if (newOffer) local("Joined folder problem") { store.confirmNewOffer(device) }
            action()
            null
        }
    }

    private fun launchConnection(
        scope: CoroutineScope, desktop: JoinedOwnerRuntime, dial: JoinedDial, openHolder: (suspend () -> Unit)? = null,
    ) {
        runtime = desktop
        outcome = null
        connection = scope.launch { runConnection(scope, desktop, dial, openHolder) }
    }

    private suspend fun runConnection(
        scope: CoroutineScope, desktop: JoinedOwnerRuntime, dial: JoinedDial, openHolder: (suspend () -> Unit)?,
    ) {
        var started = false
        var connected = false
        val joined = JoinedConnection(device, server.pins.shell, dial, store::nextProtocol, openHolder) {
            local("Joined folder problem", store::beforeRedeem)
        }
        report {
            joined.run(prepare = {
                if (!started) {
                    local("Joined folder problem") { device.committed(root.path.resolve("device").toFile()) }
                    local("Core failed to start") { desktop.start(scope, device) }
                    started = true
                    status("joined")
                }
            }, onActive = {
                local("Runtime refused", desktop::active)
                connected = true
                status("connected")
            }, onClose = {
                if (connected) {
                    connected = false
                    local("Runtime refused", desktop::disconnected)
                    status("disconnected")
                }
            })
        }
    }

    private suspend fun report(action: suspend () -> String?) {
        val result = runCatching { action() }.getOrElse { error ->
            if (error !is Exception || error is CancellationException) throw error
            if (error is LocalJoinFailure) error.message else failureText("Joined connection failed", error)
        }
        if (result != null) {
            outcome = result
            status("refused: $result")
        }
    }

    /** A failed runtime shutdown retains the root lock. Call close again to retry shutdown. */
    suspend fun close(): Unit = withContext(NonCancellable) {
        lifecycle.withLock {
            if (closed) return@withLock
            closing = true
            try {
                connection?.cancelAndJoin()
            } finally {
                local("Runtime refused") { runtime?.close() }
                local("Joined folder problem", root::close)
                closed = true
                status("stopped")
            }
        }
    }

    companion object {
        fun open(home: Path, server: JoinedServer? = null, status: (String) -> Unit = {}): JoinedOwner {
            server?.validate()
            val create = Files.notExists(home.resolve(".baken-joined"))
            check(!create || server != null) { "Joined server configuration required" }
            val root = JoinedRoot.open(home, create = create)
            return runCatching {
                val store = JoinedOwnerStore(root)
                val (saved, device) = store.open(server)
                JoinedOwner(root, saved, store, device, status)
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

    fun holderExecutor() = desktop.holderExecutor()

    override fun active() = desktop.onActive()
    override fun disconnected() = desktop.onClose()
    override suspend fun close() = desktop.close(releaseRoot = false)
}

internal class LocalJoinFailure(message: String) : IllegalStateException(message)

private fun failureText(stage: String, error: Exception) = "$stage (${error.javaClass.simpleName})"

private inline fun <T> local(stage: String, action: () -> T): T = runCatching(action).getOrElse { error ->
    if (error !is Exception || error is CancellationException) throw error
    if (error is LocalJoinFailure) throw error
    throw LocalJoinFailure(failureText(stage, error))
}
