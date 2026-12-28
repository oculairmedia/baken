package ca.oculair.baken.data.node.control.profile

import ca.oculair.baken.data.model.AgentId
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AgentProfileTransactionTest {
    @Test
    fun switchesOwnedModelsOnly(): Unit = fixture { root ->
        val txn = transaction(root)
        txn.switch(bindings)
        assertEquals(record("a", "profile/main"), read(root, AGENT))
        assertEquals(record("a", "profile/other"), read(root, SECOND))
        assertEquals(record("a", "profile/main"), read(root, DEFAULT))
        assertEquals(record("a", null), read(root, EMPTY))
        assertEquals(record("b", "openai/main"), read(root, FOREIGN))
    }

    @Test
    fun refusesMissingAndAmbiguousBindingsBeforeWriting(): Unit = fixture { root ->
        val txn = transaction(root)
        val error = assertFailsWith<IllegalArgumentException> { txn.switch(bindings - "profile/other") }
        assertTrue(error.message.orEmpty().contains("openai/other (1)"))
        val ambiguous = bindings + ("profile/duplicate" to "openai/main")
        assertFailsWith<IllegalArgumentException> { txn.switch(ambiguous) }
        assertEquals(record("a", "openai/main"), read(root, AGENT))
        txn.switch(ambiguous, mapOf("openai/main" to "profile/main"))
        assertEquals(record("a", "profile/main"), read(root, AGENT))
    }

    @Test
    fun resumesAfterFirstWriteAndRestoresWithoutClobbering(): Unit = fixture { root ->
        val interrupted = transaction(root) { read(root, AGENT) != record("a", "openai/main") }
        assertFailsWith<IllegalStateException> { interrupted.switch(bindings) }
        assertEquals(record("a", "profile/main"), read(root, AGENT))
        assertEquals(record("a", "openai/other"), read(root, SECOND))
        val txn = transaction(root)
        txn.switch(bindings)
        assertEquals(record("a", "profile/other"), read(root, SECOND))
        write(root, SECOND, record("a", "openai/changed"))
        txn.restore()
        assertEquals(record("a", "openai/main"), read(root, AGENT))
        assertEquals(record("a", "openai/changed"), read(root, SECOND))
        assertEquals(record("a", "openai/main"), read(root, DEFAULT))
    }

    @Test
    fun unreadableDefaultBlocksOnlyItsOwner(): Unit = fixture { root ->
        write(root, "conversations/Y29udmVyc2F0aW9uOnVua25vd24/conversation.json", "{")
        write(root, DEFAULT, "{")
        val error = assertFailsWith<IllegalArgumentException> { transaction(root).switch(bindings) }
        assertTrue(error.message.orEmpty().contains("1 unreadable"))
        write(root, DEFAULT, record("a", "openai/main"))
        transaction(root).switch(bindings)
        assertEquals(record("a", "profile/main"), read(root, AGENT))
    }

    private fun transaction(root: Path, busy: () -> Boolean = { false }) =
        AgentProfileTransaction(root, AgentId("a"), heldHere = { true }, busy = busy)

    private fun fixture(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("profile-transaction")
        try {
            write(root, AGENT, record("a", "openai/main"))
            write(root, DEFAULT, record("a", "openai/main"))
            write(root, SECOND, record("a", "openai/other"))
            write(root, EMPTY, record("a", null))
            write(root, FOREIGN, record("b", "openai/main"))
            block(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun record(owner: String, model: String?) =
        """{ "agentId":"$owner", "model":${model?.let { "\"$it\"" } ?: "null"}, "model_settings":{"model":"untouched"} }"""

    private fun read(root: Path, file: String) = Files.readString(root.resolve("backend/$file"))

    private fun write(root: Path, file: String, text: String) {
        val path = root.resolve("backend/$file")
        Files.createDirectories(path.parent)
        Files.writeString(path, text)
    }

    private val bindings = mapOf("profile/main" to "openai/main", "profile/other" to "openai/other")

    private companion object {
        const val AGENT = "agents/YQ.json"
        const val DEFAULT = "conversations/ZGVmYXVsdDph/conversation.json"
        const val SECOND = "conversations/Y29udmVyc2F0aW9uOnNlY29uZA/conversation.json"
        const val EMPTY = "conversations/Y29udmVyc2F0aW9uOmVtcHR5/conversation.json"
        const val FOREIGN = "conversations/ZGVmYXVsdDpi/conversation.json"
    }
}
