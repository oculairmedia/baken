package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.GenesisRequest
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.core.ffi.NodeInfo
import com.letta.mobile.core.ffi.NodeOptions
import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.core.ffi.Transport
import com.letta.mobile.core.ffi.nodeIdOfSecretKey
import com.letta.mobile.core.ffi.signGenesisOp
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStore
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** How the slice sets its node up. */
data class CoreNodeSliceConfig(
    /** The slice's own directory: the node's store and an empty backend directory live under it. */
    val dataDir: File,
    /** The node's class, for node.info. */
    val nodeClass: NodeClass,
    /** The Baken build, for node.info. */
    val appVersion: String,
    /** Tokio worker threads for the node's runtime. */
    val workerThreads: UInt,
)

/** How long each step of a slice run took, in milliseconds of the platform's monotonic clock. */
data class CoreNodeSliceTimings(
    /** The first call into `baken_core`: JNA loads and registers the library and checks its contract. */
    val nativeLoadMs: Long,
    /** Building the node (its options, transport and foreign traits); nothing runs yet. */
    val createMs: Long,
    /** `start`: key, store, the node's runtime, the endpoint bind. */
    val startMs: Long,
    /** The first `info` after start. */
    val firstInfoMs: Long,
) {
    /** One line with every timing, for a log. */
    fun line(): String =
        "native load $nativeLoadMs ms, create $createMs ms, Node::start $startMs ms, first node.info $firstInfoMs ms"
}

/** What one slice run read and measured. */
data class CoreNodeSliceReport(
    /** The started node's id, hex. */
    val nodeHex: String,
    /** node.info as the core answered it. */
    val info: NodeInfo,
    /** How long each step took. */
    val timings: CoreNodeSliceTimings,
) {
    /** One line with the node.info fields a reader checks. */
    fun infoLine(): String =
        "node.info node=${nodeHex.take(NODE_PREFIX)} schema=${info.schema} os=${info.os} app=${info.appVersion} " +
            "letta-code=${info.lettaCodeVersion} store=${info.storeFormat.major}.${info.storeFormat.minor} " +
            "capabilities=${info.capabilities.joinToString(",")}"

    private companion object {
        const val NODE_PREFIX = 16
    }
}

/**
 * The first end-to-end call into the Rust core: load `baken_core`, create a node, start it, read
 * node.info, stop it. The node is a constellation of one, founded by its own key with a fixed
 * genesis (so every run reopens the same store), on an iroh endpoint bound to loopback with no
 * relays and no discovery: it shares the platform's node identity without ever announcing it.
 *
 * While the node runs it hears the platform's [signals]. Timings come from [elapsedMs], the
 * platform's monotonic clock. Blocking calls into the core run on [blocking], never the caller's
 * thread.
 */
class CoreNodeSlice(
    private val keys: IrohSecretKeyStore,
    private val host: RuntimeHost,
    private val signals: PlatformSignals,
    private val elapsedMs: () -> Long,
    private val blocking: CoroutineContext = Dispatchers.IO,
) {
    /** Runs the slice once under [config]; the node's platform hooks forward [signals] from [scope]. */
    suspend fun run(config: CoreNodeSliceConfig, scope: CoroutineScope): CoreNodeSliceReport {
        val key = keys.loadOrCreate()
        val loadStart = elapsedMs()
        val nodeHex = withContext(blocking) { nodeIdOfSecretKey(key) }
        val loaded = elapsedMs()
        val node = withContext(blocking) {
            val genesis = signGenesisOp(key, GenesisRequest(null, LABEL, ByteArray(CATALOG_ROOT_BYTES), 0uL))
            UniffiCoreNode.create(
                options(config, genesis.opId, listOf(genesis.envelope)),
                Transport.Iroh(LOOPBACK_BIND, emptyList()),
                host,
                CorePlatformHooks(keys, signals, scope),
            )
        }
        val created = elapsedMs()
        try {
            node.start()
            val started = elapsedMs()
            val info = node.info()
            val read = elapsedMs()
            val timings = CoreNodeSliceTimings(loaded - loadStart, created - loaded, started - created, read - started)
            return CoreNodeSliceReport(nodeHex, info, timings)
        } finally {
            node.stop()
            node.close()
        }
    }

    private fun options(config: CoreNodeSliceConfig, constellation: String, ops: List<ByteArray>): NodeOptions {
        val backend = File(config.dataDir, "backend").apply { mkdirs() }
        return NodeOptions(
            backendDir = backend.path,
            dataDir = File(config.dataDir, "node").apply { mkdirs() }.path,
            `class` = config.nodeClass,
            appVersion = config.appVersion,
            workerThreads = config.workerThreads,
            constellation = constellation,
            membershipOps = ops,
            tickMs = TICK_MS,
            watchDebounceMs = WATCH_DEBOUNCE_MS,
        )
    }

    private companion object {
        const val LABEL = "core slice"
        const val CATALOG_ROOT_BYTES = 16
        const val LOOPBACK_BIND = "127.0.0.1:0"
        const val TICK_MS = 1_000uL
        const val WATCH_DEBOUNCE_MS = 250uL
    }
}
