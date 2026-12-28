package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.runtime.host.LettaCodeRuntimePatches
import java.io.File
import java.io.RandomAccessFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Accept the installed runtime's absolute paths, never the personal runtime's launch environment. */
internal class JoinedBundle(private val root: JoinedRoot, private val node: File, private val entry: File) {
    private val status = root.path.resolve("loader.status").toFile()
    private val runtime = JoinedNode(root, node, entry)
    private val expected = stagedVersion()

    fun desktop(peer: String) = JoinedDesktop(root, entry.parentFile, ::launch, peer, runtimeVersion = expected)

    fun launch(environment: Map<String, String>, registry: TurnLedgerRegistry): JoinedChild {
        val config = root.home.resolve(".letta").toFile()
        val env = environment + ("LETTA_CONFIG_DIR" to config.path)
        val patches = checkNotNull(LettaCodeRuntimePatches.shippedBeside(node))
        val mod = patches.resolve(LettaCodeRuntimePatches.PROFILE_PROVIDER_PATH)
        LettaCodeRuntimePatches.installProfileProvider(mod, config.resolve("mods"))
        check(!status.exists() || status.delete())
        val child = runtime.start(LettaCodeRuntimePatches.launchEnvironment(node, entry, env, status), registry)
        return runCatching {
            check(joinedRuntime(entry.parentFile, status.readText()) == expected)
            child
        }.onFailure { child.close() }.getOrThrow()
    }

    private fun stagedVersion(): String {
        require(node.isAbsolute && node.isFile && node.name == "node.exe")
        require(entry == node.resolveSibling("node_modules/@letta-ai/letta-code/letta.js") && entry.isFile)
        val manifest = Json.parseToJsonElement(node.resolveSibling("runtime-manifest.json").readText()).jsonObject
        val tail = RandomAccessFile(entry, "r").use { file ->
            val size = minOf(file.length(), RECEIPT_BYTES)
            file.seek(file.length() - size)
            ByteArray(size.toInt()).also { file.readFully(it) }.decodeToString()
        }
        val line = tail.trimEnd().substringAfterLast('\n')
        require(line.startsWith(MARKER))
        val receipt = Json.parseToJsonElement(line.removePrefix(MARKER)).jsonObject
        val version = joinedRuntime(entry.parentFile, receipt.getValue("summary").jsonPrimitive.content)
        check(version.substringBefore("+lcp:") == "letta-code@" + manifest.getValue("lettaCode").jsonPrimitive.content)
        return version
    }

    companion object {
        internal fun fromInstallation(root: JoinedRoot, node: File, entry: File) = JoinedBundle(root, node, entry)

        private const val RECEIPT_BYTES = 1024L
        private const val MARKER = "// baken-runtime-v1 "
    }
}
