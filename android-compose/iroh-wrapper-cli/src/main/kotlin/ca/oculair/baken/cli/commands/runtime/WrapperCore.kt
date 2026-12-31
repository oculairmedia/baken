package ca.oculair.baken.cli.commands.runtime

import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import ca.oculair.baken.data.node.core.policy.EmbeddedNodePolicy
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.node.core.runtime.HeadlessCoreNetwork
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf

/** The wrapper never assumes ownership of a backend served over an external WebSocket. */
internal class WrapperCoreOptions(
    defaultEnabled: Boolean = System.getenv("BAKEN_CORE_NODE") in setOf("1", "true", "identity"),
) : OptionGroup() {
    val enabled by option(
        "--core-node",
        help = "Run the Rust node (loopback by default) with --own-app-server (BAKEN_CORE_NODE=1).",
    ).flag(default = defaultEnabled)

    private val dataDir by option(
        "--core-node-dir",
        envvar = "BAKEN_CORE_NODE_DIR",
        help = "Private directory for the headless core key and store.",
    )

    private val bindAddress by option(
        "--core-iroh-bind",
        help = "Opt in to a separate Rust Iroh endpoint on 0.0.0.0:<port>. Requires --iroh-secret-key-file.",
    )

    val directOnly by option(
        "--core-no-relays", "--direct-only",
        help = "Disable relays on both endpoints. Local core discovery stays on.",
    ).flag()

    private val membership by option(
        "--core-membership",
        help = "Bootstrap using the genesis id and signed envelopes (one hex value per line).",
    )

    private val peer by option("--core-peer", help = "Keep a session with this active member (baken-peer:v1:...).")

    private val receipt by option("--core-receipt", help = "Write the verified membership and parity to a new file.")

    fun validateLegacyLaunch(ownAppServer: Boolean, backend: File?) {
        require(!enabled || ownAppServer) { "--core-node requires --own-app-server" }
        if (backend != null) {
            require(EmbeddedNodePolicy.legacyBackendAllowed(backend)) { "Reserved managed runtime backend cannot start in legacy mode" }
        }
    }

    suspend fun connect(core: AlwaysOnCore) {
        peer?.let { core.connectMember(it, receipt?.let(::File)) }
    }

    fun network(key: String?, kotlinPort: String): HeadlessCoreNetwork? {
        require(receipt == null || peer != null) { "--core-receipt requires --core-peer" }
        val bind = bindAddress
        if (bind == null) {
            require((!enabled || !directOnly) && membership == null && peer == null) { "Core network options require --core-iroh-bind" }
            return null
        }
        require(enabled) { "--core-iroh-bind requires --core-node" }
        require(!key.isNullOrBlank()) { "--core-iroh-bind requires --iroh-secret-key-file" }
        val port = bind.substringAfterLast(':').toIntOrNull()
        require(port == 0 || port != kotlinPort.toIntOrNull()) { "Core and Kotlin UDP ports must differ" }
        return HeadlessCoreNetwork(File(key), bind, directOnly, membership?.let(::File))
    }

    /** The headless core's private directory. */
    fun directory(): File = dataDir?.let(::File) ?: ca.oculair.baken.data.bakenhome.BakenHome.file("wrapper-core")

    fun bind(scope: CoroutineScope, bindings: WrapperCoreBindings, network: HeadlessCoreNetwork?): AlwaysOnCore {
        return AlwaysOnCore(
            scope, bindings, directory(), packagedLibrary(), PlatformSignals(flowOf(true), emptyFlow()), network,
        )
    }

    private fun packagedLibrary(): File {
        val jar = File(WrapperCoreOptions::class.java.protectionDomain.codeSource.location.toURI())
        val library = File(jar.parentFile, "libbaken_core.so")
        require(library.isFile) { "Missing libbaken_core.so in the wrapper distribution" }
        return library
    }
}

/**
 * Resolve the installed executable just as the owned child does, following npm launcher symlinks. With
 * [profiles], the owned App Server's spawns read this node's profile files from there (runtime-host-v1 RH-12a),
 * written from the operator's files the wrapper's [environment] names.
 */
internal class WrapperCoreBindings(
    override val appServer: LocalAppServerHost,
    private val backend: File,
    private val command: String,
    private val status: String?,
    private val profiles: File? = null,
    private val environment: () -> Map<String, String> = System::getenv,
) : CoreNodeRuntimeBindings() {
    override val turns = TurnLedgerRegistry()

    override fun backendDir(): File = backend

    override fun launchEnvironment(): Map<String, String> = environment()

    override fun runtimeProfileDirectory(): File? = profiles

    override fun patchStatusFile(): File? = status?.takeIf(String::isNotBlank)?.let(::File) ?: super.patchStatusFile()

    override fun lettaEntryPoint(): File? {
        val file = File(command)
        if (file.parent != null) return file.takeIf(File::isFile)?.canonicalFile
        return System.getenv("PATH").orEmpty().splitToSequence(File.pathSeparator)
            .map { File(it, command) }
            .firstOrNull { it.isFile && it.canExecute() }
            ?.canonicalFile
    }
}
