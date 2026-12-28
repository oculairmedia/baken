package ca.oculair.baken.data.node.control.profile

import ca.oculair.baken.data.model.AgentId
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AgentProfileRecordTest {
    @Test
    fun changesOnlyModelAndRestoresOriginalBytes(): Unit = fixture { backend, record, original ->
        val undo = assignAgentProfileRecord(backend, AgentId("a"), profile, { true }, { false })
        assertEquals("openai/test", undo.oldValue)
        assertEquals(original.replace("openai\\/test", "profile/main"), Files.readString(record))
        undo.restore()
        assertEquals(original, Files.readString(record))
    }

    @Test
    fun refusesMismatchBusyOrRemote(): Unit = fixture { backend, record, original ->
        assertFailsWith<IllegalArgumentException> {
            assignAgentProfileRecord(backend, AgentId("a"), profile.copy(localBinding = "openai/different"), { true }, { false })
        }
        assertFailsWith<IllegalStateException> {
            assignAgentProfileRecord(backend, AgentId("a"), profile, { true }, { true })
        }
        assertFailsWith<IllegalStateException> {
            assignAgentProfileRecord(backend, AgentId("a"), profile, { false }, { false })
        }
        assertEquals(original, Files.readString(record))
    }

    private val profile = ModelProfileOption("main", "Main", "openai/test")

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
