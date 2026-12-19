package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.data.controller.node.iroh.IrohNodeIdentity
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.data.node.diagnostics.CoreDiagnosticsSource
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import ca.oculair.baken.util.runCatchingCancellable
import java.io.File
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a core node keeps its store, what it calls into, and how it reports. */
class CoreNodeActivationConfig(
    /** The parent of the per-identity store directory. */
    val directory: File,
    val native: CoreNodeNative,
    /** The tag of every log line and telemetry event. */
    val tag: String,
    /** The Kotlin node's id for a secret; the core must agree with it before the node is published. */
    val kotlinNodeId: (ByteArray) -> String = IrohNodeIdentity::nodeIdHexFromSecretBytes,
    val dispatcher: CoroutineDispatcher = Dispatchers.IO,
)

/**
 * Runs a core node beside the app's Kotlin node within the process's lifetime, the same on desktop
 * and Android. Starting loads the library, checks that the core derives the Kotlin node's identity
 * from [keys], starts the node, checks that its membership holds that identity as active, and only
 * then publishes the handle. A missing library, a link error or any failed check leaves the node
 * unpublished and the app unaffected. [stop] withdraws the handle and stops the node; it can start
 * again. [shutdown] does the same for good, before the process exits.
 */
class CoreNodeActivation(
    /** The process's scope: the node runs in it, and so do the moves it starts (they outlive any one picker). */
    internal val processScope: CoroutineScope,
    private val keys: IrohSecretKeyStore,
    private val config: CoreNodeActivationConfig,
) {
    private val lifecycle = Any()
    private var job: Job? = null
    private var shuttingDown = false
    private val running = MutableStateFlow<CoreNodeHandle?>(null)

    /** Published only after the native node starts with the host's existing identity. */
    val node: StateFlow<CoreNodeHandle?> = running.asStateFlow()

    /** Resolves the read-only diagnostics port only while the native handle is bound. */
    val diagnostics: Flow<CoreDiagnosticsSource?> = node.map { handle ->
        handle?.let { active -> CoreDiagnosticsSource { active.readCoreDiagnostics() } }
    }

    /**
     * Starts the node off the caller's thread; does nothing while it runs or after [shutdown]. A start
     * while the previous node is still stopping waits for that node to close before it creates one.
     */
    @OptIn(DelicateCoroutinesApi::class)
    fun start() {
        synchronized(lifecycle) {
            if (shuttingDown || job?.isActive == true) return
            val previous = job
            // ATOMIC: a restart cancelled before it runs still waits out the old teardown, so whoever
            // stops it, and any later start, never see the old node's store as free while it closes.
            job = processScope.launch(config.dispatcher, CoroutineStart.ATOMIC) {
                // Two nodes must never hold the same store, so the stopping one finishes first.
                withContext(NonCancellable) { previous?.join() }
                ensureActive()
                activate()
            }
        }
    }

    /**
     * Withdraws the handle and waits for the native node to stop; [start] may run it again. Every
     * caller waits for the same teardown, however many stop at once.
     */
    suspend fun stop() {
        synchronized(lifecycle) { job }?.cancelAndJoin()
    }

    /** Withdraws the handle and finishes native shutdown; nothing starts the node again. */
    suspend fun shutdown() {
        synchronized(lifecycle) { shuttingDown = true }
        stop()
    }

    /** Runs the node while [enabled] is true and stops it while false, until the caller is cancelled. */
    suspend fun followOptIn(enabled: Flow<Boolean>) {
        try {
            enabled.distinctUntilChanged().collect { on -> if (on) start() else stop() }
        } finally {
            withContext(NonCancellable) { stop() }
        }
    }

    private suspend fun CoroutineScope.activate() {
        runCatchingCancellable {
            if (config.native.load()) runNode() else log("library unavailable")
        }.onFailure { failure ->
            when (failure) {
                is LinkageError -> log("library could not be linked")
                // Foreign failures can carry arbitrary strings. Only record the error type.
                is Exception -> log("activation failed (${failure.javaClass.simpleName})")
                else -> throw failure
            }
        }
    }

    private suspend fun CoroutineScope.runNode() {
        val secret = keys.loadOrCreate()
        val expectedId = config.kotlinNodeId(secret)
        val (coreId, loadTime) = measureTimedValue { config.native.nodeIdOf(secret) }
        if (expectedId != coreId) return log("Iroh and core node identities differ")
        val handle = config.native.create(config.directory.resolve(coreId), secret, this)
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
            Telemetry.event(config.tag, "identity.ready", "libraryLoadMs" attr loadTime.inWholeMilliseconds)
            log("ready libraryLoadMs=${loadTime.inWholeMilliseconds}")
            awaitCancellation()
        } finally {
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

    private fun log(detail: String) {
        System.err.println("[${config.tag}] $detail")
    }
}
