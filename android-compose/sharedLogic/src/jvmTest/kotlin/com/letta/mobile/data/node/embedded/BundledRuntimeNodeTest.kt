package com.letta.mobile.data.node.embedded

import com.letta.mobile.data.node.host.AppServerProcessSource
import com.letta.mobile.data.node.info.RuntimePatchSet
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class BundledRuntimeNodeTest {
    private val root = createTempDirectory("bundled-runtime-node").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun node(statusFile: File?) = BundledRuntimeNode(
        ownedProcess = AppServerProcessSource.Owned { null },
        backendDirectory = { File(root, "backend") },
        appServer = { null },
        logFile = File(root, "node.log"),
        stateDirectory = File(root, "node"),
        runtimePatchStatusFile = statusFile,
    )

    @Test
    fun `the node reports the patch set the loader of its runtime wrote`() {
        val status = File(root, "runtime/lcp-patches.status")
        val patches = node(status).spec().ports.runtimePatches
        assertEquals(RuntimePatchSet.UNKNOWN, patches.current(), "before the runtime has booted")

        val digest = "0123456789abcdef".repeat(4)
        status.parentFile.mkdirs()
        status.writeText("lcp-patches applied=46 skipped=0 ids_sha256=$digest\n")
        assertEquals(
            RuntimePatchSet(source = RuntimePatchSet.SOURCE_STATUS_FILE, applied = 46, skipped = 0, digest = digest),
            patches.current(),
        )

        // The runtime host deletes the file before each spawn: a restart without the loader is unknown.
        status.delete()
        assertEquals(RuntimePatchSet.UNKNOWN, patches.current())
    }

    @Test
    fun `a runtime without the loader has no patch set`() {
        assertEquals(RuntimePatchSet.UNKNOWN, node(statusFile = null).spec().ports.runtimePatches.current())
    }
}
