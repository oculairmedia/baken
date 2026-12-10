package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.GenesisRequest
import com.letta.mobile.core.ffi.MemberStatus
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.core.ffi.NodeOptions
import com.letta.mobile.core.ffi.Transport
import com.letta.mobile.core.ffi.nodeIdOfSecretKey
import com.letta.mobile.core.ffi.signGenesisOp
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import com.letta.mobile.data.controller.node.iroh.IrohNodeIdentity
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStore
import com.letta.mobile.data.node.diagnostics.CoreDiagnosticsSource
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import java.io.File
import java.security.SecureRandom
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the desktop's optional diagnostic node within the app process's lifetime. [signals] are
 * forwarded to the node while it runs.
 */
class CoreIdentityProcess(
    private val processScope: CoroutineScope,
    private val keys: IrohSecretKeyStore,
    private val directory: File,
    private val signals: PlatformSignals,
) {
    private val lifecycle = Any()
    private var job: Job? = null
    private var shuttingDown = false
    private val running = MutableStateFlow<CoreNodeHandle?>(null)
    private val joinFlow = MutableStateFlow<ConstellationMembersSection?>(null)

    /** Published only after the native node starts with the host's existing identity. */
    val node: StateFlow<CoreNodeHandle?> = running.asStateFlow()

    /**
     * The constellation's devices over the bound node (its roster, and an admin's invite, admit and
     * revoke, signed with the host's key), while it runs; null otherwise.
     */
    val members: StateFlow<ConstellationMembersSection?> = joinFlow.asStateFlow()

    /** Resolves the read-only diagnostics port only while the native handle is bound. */
    val diagnostics: Flow<CoreDiagnosticsSource?> = node.map { handle ->
        handle?.let { active -> CoreDiagnosticsSource { active.readCoreDiagnostics() } }
    }

    /** Starts after the desktop prewarm without waiting for disk or native code on the UI thread. */
    fun start() {
        synchronized(lifecycle) {
            if (shuttingDown || job != null) return
            job = processScope.launch(Dispatchers.IO) { activate() }
        }
    }

    /** Withdraws the binding and finishes native shutdown before process exit. */
    suspend fun shutdown() {
        val task = synchronized(lifecycle) {
            shuttingDown = true
            job
        }
        task?.cancelAndJoin()
    }

    private suspend fun CoroutineScope.activate() {
        try {
            val library = CoreSliceLaunch.fromSystem().library ?: return log("library unavailable")
            runNode(library)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LinkageError) {
            log("library could not be linked")
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            // Foreign failures can carry arbitrary strings. Only record the error type.
            log("activation failed (${failure.javaClass.simpleName})")
        }
    }

    private suspend fun CoroutineScope.runNode(library: File) {
        val secret = keys.loadOrCreate()
        val expectedId = IrohNodeIdentity.nodeIdHexFromSecretBytes(secret)
        System.setProperty("uniffi.component.baken_core.libraryOverride", library.absolutePath)
        val (coreId, loadTime) = measureTimedValue { nodeIdOfSecretKey(secret) }
        if (expectedId != coreId) return log("Iroh and core node identities differ")
        val handle = createNode(directory.resolve(coreId), secret)
        try {
            // A quit during FFI start must still leave a node that we can stop deterministically.
            val startedId = withContext(NonCancellable) { handle.start() }
            currentCoroutineContext().ensureActive()
            if (startedId != coreId) return log("started core node identity differs")
            val members = handle.membership().members
            if (members.none { it.nodeId == coreId && it.status == MemberStatus.ACTIVE }) {
                return log("diagnostic store does not contain the current identity")
            }
            running.value = handle
            joinFlow.value = ConstellationMembersSection(CoreConstellationMembership(handle, FixedIrohSecretKeyStore(secret)), this)
            Telemetry.event(TAG, "identity.ready", "libraryLoadMs" attr loadTime.inWholeMilliseconds)
            log("ready libraryLoadMs=${loadTime.inWholeMilliseconds}")
            awaitCancellation()
        } finally {
            joinFlow.value = null
            running.value = null
            withContext(NonCancellable) {
                try {
                    handle.stop()
                } finally {
                    handle.close()
                }
            }
        }
    }

    private fun CoroutineScope.createNode(directory: File, secret: ByteArray): CoreNodeHandle {
        val genesis = CoreGenesisFile(directory).loadOrCreate {
            val root = ByteArray(CATALOG_ROOT_BYTES).also(SecureRandom()::nextBytes)
            signGenesisOp(secret, GenesisRequest(null, null, root, 0uL))
        }
        val backend = directory.resolve("backend")
        check(backend.isDirectory || backend.mkdirs()) { "cannot create core diagnostic backend" }
        val options = NodeOptions(
            backendDir = backend.path,
            dataDir = directory.path,
            `class` = NodeClass.DESKTOP,
            appVersion = System.getProperty("jpackage.app-version") ?: "dev",
            workerThreads = 1u,
            constellation = genesis.opId,
            membershipOps = listOf(genesis.envelope),
            tickMs = 1_000uL,
            watchDebounceMs = 250uL,
        )
        return UniffiCoreNode.create(
            options,
            Transport.Iroh("127.0.0.1:0", emptyList()),
            NoRuntimeHost(),
            CorePlatformHooks(FixedIrohSecretKeyStore(secret), signals, this),
        )
    }

    private fun log(detail: String) {
        System.err.println("[$TAG] $detail")
    }

    private companion object {
        const val TAG = "BakenCoreIdentity"
        const val CATALOG_ROOT_BYTES = 16
    }
}

/**
 * Binds the opted-in diagnostic node to the host process and stops it before returning. The node
 * gets the host's [signals] while it runs.
 */
suspend fun CoroutineScope.withCoreIdentity(
    keys: IrohSecretKeyStore,
    signals: PlatformSignals,
    run: (CoreIdentityProcess?) -> Unit,
) {
    val requested = CoreNodeLaunch.identityRequested(System.getProperty("baken.coreNode"), System.getenv("BAKEN_CORE_NODE"))
    val directory = File(System.getProperty("user.home"), ".letta-mobile/core-node")
    val core = if (requested) CoreIdentityProcess(this, keys, directory, signals) else null
    try {
        run(core)
    } finally {
        if (core != null) withContext(NonCancellable) { core.shutdown() }
    }
}

/** Stops diagnostics before the host resets its identity and reconfigures its connections. */
fun CoroutineScope.resetCoreIdentity(core: CoreIdentityProcess?, reset: () -> Unit) {
    CoreNodeLaunch.resetIdentity(this, core?.let { it::shutdown }, reset)
}
