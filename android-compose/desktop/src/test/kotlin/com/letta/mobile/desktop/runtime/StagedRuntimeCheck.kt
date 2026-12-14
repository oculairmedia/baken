package com.letta.mobile.desktop.runtime

import com.letta.mobile.data.node.info.NodeFacts
import com.letta.mobile.data.node.info.NodeInfoService
import com.letta.mobile.data.node.info.NodeRuntimeFacts
import com.letta.mobile.data.node.info.RuntimePatchStatusFileSource
import com.letta.mobile.data.runtime.host.LettaCodeRuntimePatches
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Packaging integration test. Execute the actual CLI with isolated homes, without starting a server. */
internal object StagedRuntimeCheck {
    // The pinned bundle loads agent records natively. See patch-loader-abort-orphaned-run.test.ts.
    private const val EXPECTED_APPLIED = 47
    private const val TIMEOUT_SECONDS = 45L

    @JvmStatic
    fun main(args: Array<String>) {
        val (staged, images, version) = args
        val packaged = File(images).walkTopDown().maxDepth(6)
            .filter { it.name == "resources" && it.resolve("letta-code-runtime").isDirectory }
            .single()
        val stagedDigest = verify(File(staged), version)
        val packagedDigest = verify(packaged, version)
        assertEquals(stagedDigest, packagedDigest, "packaging changed the patch set")
        println("node.info letta-code=$version applied=$EXPECTED_APPLIED skipped=0 ids_sha256=$packagedDigest")
    }

    private fun verify(resources: File, version: String): String {
        val inputs = DesktopRuntimeLocationInputs(
            property = { null },
            environment = { null },
            resourcesRoot = resources,
            isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
        )
        val installation = assertNotNull(DesktopLettaCodeRuntimeLocator.locate(inputs), resources.path)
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
            assertEquals(EXPECTED_APPLIED, info.runtimePatches.applied, resources.path)
            assertEquals(0, info.runtimePatches.skipped, resources.path)
            assertNotNull(info.runtimePatches.digest, "node.info must carry the applied patch IDs digest")
        } finally {
            home.deleteRecursively()
        }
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
