package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.CoreNode
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.NodeBindings
import ca.oculair.baken.core.ffi.NodeClass
import ca.oculair.baken.core.ffi.NodeOptions
import ca.oculair.baken.core.ffi.Transport
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.node.info.RuntimePatchStatusFileSource
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * The calls [CoreNodeActivation] makes into the Rust core. [BakenCoreNative] binds them to the
 * `baken_core` library; tests bind fakes so the activation runs without native code.
 */
interface CoreNodeNative {
    /** Makes the library loadable; false when this installation does not carry it. */
    fun load(): Boolean

    /** The core's node id (hex) for [secret]: the first call that crosses into the library. */
    fun nodeIdOf(secret: ByteArray): String

    /** A stopped node keeping its store in [directory], keyed by [secret]; signals forward from [scope]. */
    fun create(directory: File, secret: ByteArray, scope: CoroutineScope): CoreNodeHandle
}

/**
 * What kind of node a platform runs: its [nodeClass], the [appVersion] node.info reports, the core's
 * [workerThreads], and the [signals] its platform hooks forward. The default transport listens on loopback only.
 * The desktop supplies its [runtime] and a light node uses [NoRuntimeHost]. Explicit [bindings] replace the runtime defaults.
 * Only the light node reads [packagedPatches] when a build ships a prepatched bundle.
 */
class CoreNodeSpec(
    val nodeClass: NodeClass,
    val appVersion: String,
    val workerThreads: UInt,
    val signals: PlatformSignals,
    val runtime: CoreNodeRuntime? = null,
    val bindings: NodeBindings? = null,
    val packagedPatches: RuntimePatchStatusFileSource? = null,
)

/**
 * [CoreNodeNative] over the generated bindings. [locateLibrary] finds the library file where the
 * platform's loader cannot (the desktop's app resources); null leaves the search to JNA, which on
 * Android finds `libbaken_core.so` among the APK's native libraries.
 */
class BakenCoreNative internal constructor(
    private val spec: CoreNodeSpec,
    private val bindAddress: String,
    private val locateLibrary: (() -> File?)?,
    private val relays: List<String> = emptyList(),
    private val bootstrap: File? = null,
) : CoreNodeNative {
    /** All normal and diagnostic callers are loopback-only. */
    constructor(spec: CoreNodeSpec, locateLibrary: (() -> File?)? = null) : this(spec, LOOPBACK_BIND, locateLibrary)

    override fun load(): Boolean {
        val locate = locateLibrary ?: return true
        val library = locate() ?: return false
        claimCoreLibrary(library)
        return true
    }

    override fun nodeIdOf(secret: ByteArray): String = nodeIdOfSecretKey(secret)

    override fun create(directory: File, secret: ByteArray, scope: CoroutineScope): CoreNodeHandle =
        create(directory, secret, scope, Transport.Iroh(bindAddress, relays))

    internal fun create(directory: File, secret: ByteArray, scope: CoroutineScope, transport: Transport): CoreNodeHandle {
        val (constellationId, envelopes) = membership(directory, secret)
        val backend = spec.runtime?.backendDir() ?: directory.resolve("backend")
        spec.runtime?.scratch?.let {
            it.verifyBackend(backend)
            it.verifyStore(directory, constellationId)
        }
        check(backend.isDirectory || backend.mkdirs()) { "cannot create core node backend" }
        val options = NodeOptions(
            backendDir = backend.path,
            dataDir = directory.path,
            `class` = spec.nodeClass,
            appVersion = spec.appVersion,
            workerThreads = spec.workerThreads,
            constellation = constellationId,
            membershipOps = envelopes,
            tickMs = TICK_MS,
            watchDebounceMs = WATCH_DEBOUNCE_MS,
            bindings = spec.bindings ?: spec.runtime?.localBindings?.invoke(),
        )
        val keys = FixedIrohSecretKeyStore(secret)
        val hooks = CorePlatformHooks(keys, spec.signals, scope)
        return UniffiCoreNode(
            CoreNode(options, transport, spec.runtime?.host ?: NoRuntimeHost(spec.packagedPatches), hooks),
            Dispatchers.IO,
            bootstrap?.let { CoreMembershipBootstrap(options, keys, requiresExecution = spec.runtime?.scratch != null) },
            options.startupProfiles(spec.runtime?.profileNames?.invoke().orEmpty()),
        )
    }

    private fun membership(directory: File, secret: ByteArray): Pair<String, List<ByteArray>> {
        if (bootstrap != null) {
            require(bootstrap.isFile && bootstrap.length() in 1..MAX_BOOTSTRAP_BYTES)
            val lines = bootstrap.readLines()
            require(lines.size in 2..MAX_BOOTSTRAP_LINES && lines.first().length == ID_HEX_LENGTH)
            val genesisId = lines.first().hexToByteArray().toHexString()
            val signed = lines.drop(1).map { it.hexToByteArray() }
            require(signed.all { it.isNotEmpty() })
            return genesisId to signed
        }
        val genesis = CoreGenesisFile(directory).loadOrCreate {
            val root = ByteArray(CATALOG_ROOT_BYTES).also(SecureRandom()::nextBytes)
            signGenesisOp(secret, GenesisRequest(null, null, root, 0uL))
        }
        return genesis.opId to listOf(genesis.envelope)
    }

    private companion object {
        const val MAX_BOOTSTRAP_BYTES = 1024L * 1024
        const val MAX_BOOTSTRAP_LINES = 1025
        const val ID_HEX_LENGTH = 64
        const val LOOPBACK_BIND = "127.0.0.1:0"
        const val CATALOG_ROOT_BYTES = 16
        const val TICK_MS = 1_000uL
        const val WATCH_DEBOUNCE_MS = 250uL
    }
}

private const val CORE_LIBRARY_OVERRIDE = "uniffi.component.baken_core.libraryOverride"

@Synchronized
internal fun claimCoreLibrary(library: File) {
    val path = library.canonicalFile
    val current = System.getProperty(CORE_LIBRARY_OVERRIDE)
    check(current == null || File(current).canonicalFile == path) { "Core library override differs" }
    if (current == null) System.setProperty(CORE_LIBRARY_OVERRIDE, path.path)
}
