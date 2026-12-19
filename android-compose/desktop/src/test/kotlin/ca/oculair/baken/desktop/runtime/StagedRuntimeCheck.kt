package ca.oculair.baken.desktop.runtime

import ca.oculair.baken.data.node.info.NodeFacts
import ca.oculair.baken.data.node.info.NodeInfoService
import ca.oculair.baken.data.node.info.NodeRuntimeFacts
import ca.oculair.baken.data.node.info.RuntimePatchBootLine
import ca.oculair.baken.data.node.info.RuntimePatchSet
import ca.oculair.baken.data.node.info.RuntimePatchStatusFileSource
import ca.oculair.baken.data.runtime.host.LettaCodeRuntimePatches
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Packaging integration test. Execute the actual CLI with isolated homes, without starting a server. */
internal object StagedRuntimeCheck {
    private const val RECEIPT_MARKER = "// baken-runtime-v1 "
    private const val RECEIPT_TAIL_BYTES = 1024L
    private const val TIMEOUT_SECONDS = 45L
    private const val ARGUMENT_COUNT = 4

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == ARGUMENT_COUNT) { "Expected staged path, images path, version and patch count" }
        val (staged, images, version) = args
        val packaged = File(images).walkTopDown().maxDepth(6)
            .filter { it.name == "resources" && it.resolve("letta-code-runtime").isDirectory }
            .single()
        val expected = args.last().toInt()
        assertTrue(expected > 0, "missing patch count for the runtime pin")
        val stagedPatches = verify(File(staged), version, expected)
        val shipped = verify(packaged, version, expected)
        assertEquals(stagedPatches, shipped, "packaging changed the patch set")
        println(
            "node.info letta-code=$version source=${shipped.source} applied=${shipped.applied} " +
                "skipped=${shipped.skipped} ids_sha256=${shipped.digest}",
        )
    }

    private fun verify(resources: File, version: String, expected: Int): RuntimePatchSet {
        val inputs = DesktopRuntimeLocationInputs(
            property = { null },
            environment = { null },
            resourcesRoot = resources,
            isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
        )
        val installation = assertNotNull(DesktopLettaCodeRuntimeLocator.locate(inputs), resources.path)
        val manifest = installation.nodeExecutable.resolveSibling("runtime-manifest.json")
        val pinned = Json.parseToJsonElement(manifest.readText()).jsonObject.getValue("lettaCode").jsonPrimitive.content
        assertEquals(version, pinned, manifest.path)
        val home = Files.createTempDirectory("baken runtime check ").toFile()
        return try {
            val status = home.resolve(LettaCodeRuntimePatches.STATUS_FILE)
            val output = runVersion(installation, home, status)
            val actual = assertNotNull(Regex("""\d+\.\d+\.\d+""").find(output), "CLI version is missing").value
            assertEquals(version, actual, "CLI did not report the pinned version")
            val source = RuntimePatchStatusFileSource { status.readText() }
            val facts = NodeFacts(runtimePatches = source)
            val runtime = NodeRuntimeFacts.of(lettaCodeVersion = { actual }, models = { emptyList() })
            val info = runBlocking { NodeInfoService(facts, runtime).read() }
            assertEquals(version, info.lettaCodeVersion)
            val patches = info.runtimePatches
            assertEquals(expected, patches.applied, resources.path)
            assertEquals(0, patches.skipped, resources.path)
            assertNotNull(patches.digest, "node.info must carry the applied patch IDs digest")
            assertEquals(receipt(installation.lettaEntryPoint), patches, "node.info must report the staged status file")
            patches
        } finally {
            home.deleteRecursively()
        }
    }

    // prepare-desktop.mjs appends one small receipt. A raw CLI patched on demand must fail this check.
    private fun receipt(entry: File): RuntimePatchSet {
        val tail = RandomAccessFile(entry, "r").use { file ->
            val size = minOf(file.length(), RECEIPT_TAIL_BYTES)
            file.seek(file.length() - size)
            ByteArray(size.toInt()).also { file.readFully(it) }.decodeToString()
        }
        val line = tail.trimEnd().substringAfterLast('\n')
        assertTrue(line.startsWith(RECEIPT_MARKER), "missing staged receipt in ${entry.path}")
        val receipt = Json.parseToJsonElement(line.removePrefix(RECEIPT_MARKER)).jsonObject
        val summary = receipt.getValue("summary").jsonPrimitive.content
        return assertNotNull(RuntimePatchBootLine.parse(summary)).copy(source = RuntimePatchSet.SOURCE_STATUS_FILE)
    }

    private fun runVersion(installation: DesktopLettaCodeInstallation, home: File, status: File): String {
        val node = installation.nodeExecutable
        val entry = installation.lettaEntryPoint
        val patchEnvironment = LettaCodeRuntimePatches.launchEnvironment(node, entry, emptyMap(), status)
        assertEquals(status.absolutePath, patchEnvironment[LettaCodeRuntimePatches.STATUS_FILE_ENV])
        val output = home.resolve("version.txt")
        val process = ProcessBuilder(node.absolutePath, entry.absolutePath, "--version").apply {
            directory(home)
            redirectOutput(output)
            redirectError(home.resolve("loader.txt"))
            environment().apply {
                keys.retainAll(setOf("SystemRoot", "SYSTEMROOT", "PATH", "Path", "ComSpec", "PATHEXT"))
                for (name in listOf("HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "TEMP", "TMP", "TMPDIR")) {
                    put(name, home.absolutePath)
                }
                put("LETTA_HOME", home.resolve(".letta").absolutePath)
                putAll(patchEnvironment)
            }
        }.start()
        try {
            assertTrue(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS), "bundled CLI timed out")
            assertEquals(0, process.exitValue(), "bundled CLI failed")
            return output.readText()
        } finally {
            if (process.isAlive) {
                check(process.destroyForcibly().waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "CLI did not stop" }
            }
        }
    }
}
