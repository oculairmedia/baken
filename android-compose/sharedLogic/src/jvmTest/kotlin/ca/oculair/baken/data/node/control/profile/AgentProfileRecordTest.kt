package ca.oculair.baken.data.node.control.profile

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.runtime.RuntimeModelProfiles
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AgentProfileRecordTest {
    @Test
    fun changesOnlyModelAndRestoresOriginalBytes(): Unit = fixture { backend, record, original ->
        val undo = assignAgentProfileRecord(backend, AgentId("a"), "main", bindings(backend), { true }, { false })
        assertEquals("openai/test", undo.oldValue)
        assertEquals(original.replace("openai\\/test", "profile/main"), Files.readString(record))
        undo.restore()
        assertEquals(original, Files.readString(record))
    }

    @Test
    fun refusesMismatchBusyOrRemote(): Unit = fixture { backend, record, original ->
        assertFailsWith<IllegalArgumentException> {
            assignAgentProfileRecord(backend, AgentId("a"), "main", bindings(backend, "openai/different"), { true }, { false })
        }
        assertFailsWith<IllegalStateException> {
            assignAgentProfileRecord(backend, AgentId("a"), "main", bindings(backend), { true }, { true })
        }
        assertFailsWith<IllegalStateException> {
            assignAgentProfileRecord(backend, AgentId("a"), "main", bindings(backend), { false }, { false })
        }
        assertEquals(original, Files.readString(record))
    }

    private fun bindings(root: Path, handle: String = "openai/test"): Map<String, String> {
        val catalog = Files.writeString(root.resolve("catalog.json"), """{"main":{}}""")
        val bindings = Files.writeString(root.resolve("bindings.json"), """{"main":{"handle":"$handle"}}""")
        return mapOf(RuntimeModelProfiles.CATALOG_ENV to catalog.toString(), RuntimeModelProfiles.BINDINGS_ENV to bindings.toString())
    }

    private fun fixture(block: (Path, Path, String) -> Unit) {
        val backend = Files.createTempDirectory("agent-profile-test")
        try {
            val record = Files.createDirectory(backend.resolve("agents")).resolve("YQ.json")
            val original = """{ "model" : "openai\/test", "nested":{"model":"openai/test"}, "id":"a" }""" + "\r\n"
            Files.writeString(record, original)
            block(backend, record, original)
        } finally {
            backend.toFile().deleteRecursively()
        }
    }
}
