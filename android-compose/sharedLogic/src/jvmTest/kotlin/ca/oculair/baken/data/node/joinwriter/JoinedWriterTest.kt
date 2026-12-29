package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.core.runtime.RuntimeModelProfiles
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class JoinedWriterTest {
    @Test
    fun exclusivePrivateRootAndGateway() {
        val home = Files.createTempDirectory("synthetic home")
        try {
            JoinedRoot.open(home, create = true).use { root ->
                assertFails { JoinedRoot.open(home, create = false) }
                assertFails { root.environment() }
                val config = root.path.resolve("gateway")
                root.installGateway("http://127.0.0.1:1234/v1", "fake")
                assertFails { root.installGateway("https://example.org", " ") }
                assertEquals("http://127.0.0.1:1234/v1", root.environment()["OPENAI_BASE_URL"])
                root.installGateway("https://example.org", "other")
                assertEquals("other", root.environment()["OPENAI_API_KEY"])
                root.installGateway("http://127.0.0.1:1234/v1", "fake")
                val user = home.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
                listOf(root.path, root.store, root.backend, config, root.path.resolve("writer.lock")).forEach {
                    assertEquals(user, Files.getOwner(it))
                }
                if (Files.getFileStore(home).supportsFileAttributeView("posix")) {
                    Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-r--r--"))
                    assertFails { root.environment() }
                    Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-------"))
                }
                assertEquals("fake", root.environment()["OPENAI_API_KEY"])
                assertFalse(Files.exists(home.resolve(".baken")))
            }
            JoinedRoot.open(home, create = false).use { assertTrue(it.owned) }
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun replacementKeepsTheRunningGenerationAndFiltersCredentials() {
        val home = Files.createTempDirectory("joined profiles")
        val catalog = buildJsonObject {
            put("main", buildJsonObject {
                put("name", "Main")
                put("apiKey", "not-for-child")
            })
        }
        try {
            JoinedRoot.open(home, create = true).use { root ->
                assertFails { root.installProfiles(catalog, mapOf("main" to "https://secret@example.org")) }
                root.installProfiles(catalog, mapOf("main" to "openai/first"))
                val first = root.profileEnvironment()
                root.installProfiles(catalog, mapOf("main" to "openai/second"))
                assertEquals(listOf("profile/main"), RuntimeModelProfiles.runnable(first))
                val bindings = File(first.getValue(RuntimeModelProfiles.BINDINGS_ENV))
                assertTrue(bindings.readText().contains("openai/first"))
                val stored = File(first.getValue(RuntimeModelProfiles.CATALOG_ENV))
                assertFalse(stored.readText().contains("not-for-child"))
            }
            JoinedRoot.open(home, create = false).use { root ->
                val file = root.profileEnvironment().getValue(RuntimeModelProfiles.BINDINGS_ENV)
                assertTrue(File(file).readText().contains("openai/second"))
            }
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun placementAndReceiptFence() {
        var current = true
        var held = false
        var stopped = false
        val writer = JoinedWriter("letta-code@1+lcp:abc", { true }, { true }, { current }) {
            check(held)
            AutoCloseable { stopped = true }
        }
        assertFails { writer.start { held } }
        held = true
        writer.start { held }
        assertTrue(writer.snapshot().childRunning)
        assertFails { writer.start { held } }
        writer.beforeRelease { held = false }
        assertTrue(stopped)
        assertFalse(writer.snapshot().childRunning)
        current = false
        assertFails { writer.start { true } }
    }
}
