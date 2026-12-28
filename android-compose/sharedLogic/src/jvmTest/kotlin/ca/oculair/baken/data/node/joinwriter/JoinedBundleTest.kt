package ca.oculair.baken.data.node.joinwriter

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertFailsWith

class JoinedBundleTest {
    @Test
    fun requiresInstalledWindowsRuntimePaths(): Unit {
        val temp = createTempDirectory("joined-installation").toFile()
        try {
            JoinedRoot.open(temp.toPath(), create = true).use { root ->
                val node = temp.resolve("node.exe").apply { writeText("") }
                val entry = temp.resolve("node_modules/@letta-ai/letta-code/letta.js")
                assertFailsWith<IllegalArgumentException> { JoinedBundle.fromInstallation(root, node, entry) }
                entry.parentFile.mkdirs()
                entry.writeText("")
                val other = temp.resolve("letta.js").apply { writeText("") }
                assertFailsWith<IllegalArgumentException> { JoinedBundle.fromInstallation(root, node, other) }
                assertFailsWith<IllegalArgumentException> { JoinedBundle.fromInstallation(root, File("node.exe"), entry) }
            }
        } finally {
            temp.deleteRecursively()
        }
    }
}
