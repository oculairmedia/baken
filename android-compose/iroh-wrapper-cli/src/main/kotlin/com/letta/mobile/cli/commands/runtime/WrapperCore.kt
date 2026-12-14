package com.letta.mobile.cli.commands.runtime

import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.letta.mobile.data.node.core.PlatformSignals
import com.letta.mobile.data.node.core.TurnLedgerRegistry
import com.letta.mobile.data.node.core.runtime.AlwaysOnCore
import com.letta.mobile.data.node.core.runtime.CoreNodeRuntimeBindings
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf

/** The wrapper never assumes ownership of a backend served over an external WebSocket. */
internal class WrapperCoreOptions : OptionGroup() {
    val enabled by option(
        "--core-node",
        help = "Run the loopback Rust node with --own-app-server (BAKEN_CORE_NODE=1).",
    ).flag(default = System.getenv("BAKEN_CORE_NODE") in setOf("1", "true", "identity"))

    private val dataDir by option(
        "--core-node-dir",
        envvar = "BAKEN_CORE_NODE_DIR",
        help = "Private directory for the headless core key and store.",
    )

    fun bind(scope: CoroutineScope, bindings: WrapperCoreBindings): AlwaysOnCore {
        val directory = dataDir?.let(::File) ?: File(System.getProperty("user.home"), ".letta-mobile/wrapper-core")
        return AlwaysOnCore(scope, bindings, directory, packagedLibrary(), PlatformSignals(flowOf(true), emptyFlow()))
    }

    private fun packagedLibrary(): File {
        val jar = File(WrapperCoreOptions::class.java.protectionDomain.codeSource.location.toURI())
        val library = File(jar.parentFile, "libbaken_core.so")
        require(library.isFile) { "Missing libbaken_core.so in the wrapper distribution" }
        return library
    }
}

/** Resolve the installed executable just as the owned child does, following npm launcher symlinks. */
internal class WrapperCoreBindings(
    override val appServer: LocalAppServerHost,
    private val backend: File,
    private val command: String,
    private val status: String?,
) : CoreNodeRuntimeBindings() {
    override val turns = TurnLedgerRegistry()

    override fun backendDir(): File = backend

    override fun launchEnvironment(): Map<String, String> = System.getenv()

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
