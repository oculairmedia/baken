package ca.oculair.baken.data.node.joinwriter

import java.io.File
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertFailsWith

class JoinedBundleTest {
    @Test
    fun verifiedInfoDoesNotDependOnLoaderFile(): Unit = runTest {
        val temp = createTempDirectory("joined-receipt").toFile()
        try {
            JoinedRoot.open(temp.toPath(), create = true).use { root ->
                // JoinedOwner.configure stores the gateway before any bindings exist.
                root.installGateway("http://127.0.0.1:1234/v1", "fake")
                val fixture = StagedJoinedFixture(temp)
                val bindings = fixture.bundle(root).bindings(backgroundScope)
                val first = bindings.info.current()
                assertEquals("1.2.3", first.lettaCodeVersion)
                assertEquals(fixture.digest, first.patchIdsSha256)
                val loader = root.path.resolve("loader.status").toFile()
                loader.writeText("not a valid summary")
                assertEquals(first, bindings.info.current())
                loader.delete()
                assertEquals(first, bindings.info.current())
                fixture.entry.writeText("// baken-runtime-v1 {}")
                assertEquals("Invalid bundled runtime receipt", assertFailsWith<IllegalStateException> { fixture.bundle(root) }.message)
                fixture.writeReceipt(skipped = 1)
                assertFailsWith<IllegalStateException> { fixture.bundle(root) }
            }
        } finally {
            temp.deleteRecursively()
        }
    }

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

internal class StagedJoinedFixture(root: File) {
    val digest = "a".repeat(64)
    private val node = root.resolve("node.exe").apply { writeText("") }
    val entry = root.resolve("node_modules/@letta-ai/letta-code/letta.js")

    init {
        entry.parentFile.mkdirs()
        entry.resolveSibling("package.json").writeText("""{"version":"1.2.3"}""")
        entry.resolveSibling("lcp-patches.status").writeText(summary(0))
        node.resolveSibling("runtime-manifest.json").writeText("""{"lettaCode":"1.2.3"}""")
        writeReceipt(0)
    }

    fun writeReceipt(skipped: Int) = entry.writeText("// baken-runtime-v1 {\"summary\":${JsonPrimitive(summary(skipped))}}\n")

    fun bundle(root: JoinedRoot) = JoinedBundle.fromInstallation(root, node, entry)

    private fun summary(skipped: Int) = "lcp-patches applied=1 skipped=$skipped ids_sha256=$digest"
}
