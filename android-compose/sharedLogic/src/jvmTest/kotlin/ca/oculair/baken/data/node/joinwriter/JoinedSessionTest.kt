package ca.oculair.baken.data.node.joinwriter

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JoinedSessionTest {
    @Test
    fun disconnectSuspendsButDoesNotRevoke() {
        val home = Files.createTempDirectory("joined").toFile()
        val digest = "a".repeat(64)
        var valid = true
        var writes = false
        try {
            home.resolve("package.json").writeText("""{"version":"1.2.3"}""")
            assertFails { joinedRuntime(home) }
            home.resolve("lcp-patches.status").writeText("lcp-patches applied=1 skipped=0 ids_sha256=$digest")
            val writer = JoinedWriter(joinedRuntime(home), { true }, { true }, { valid }) {
                writes = true
                AutoCloseable { writes = false }
            }
            val session = JoinedSession(writer)
            assertFails { session.start { true } }
            session.onActive()
            session.start { true }
            assertEquals("letta-code@1.2.3+lcp:$digest", session.snapshot().runtimeVersion)
            session.onClose()
            assertTrue(writes)
            assertFalse(session.snapshot().receiptCurrent)
            valid = false
            session.membershipChanged()
            assertFalse(writes)
            assertFails { session.onActive() }
        } finally {
            home.deleteRecursively()
        }
    }
}
