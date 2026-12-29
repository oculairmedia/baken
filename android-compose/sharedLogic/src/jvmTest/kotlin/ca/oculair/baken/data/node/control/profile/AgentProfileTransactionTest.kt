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
    fun scansLongProfileRecords(): Unit {
        val prompt = "x".repeat(100_000)
        assertEquals("openai/main", stringValue(modelToken("""{"prompt":"$prompt","model":"openai/main"}""").value))
    }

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
    fun retriesRestoreAfterRecordBecomesReadable(): Unit = fixture { root ->
        val txn = transaction(root)
        txn.switch(bindings)
        val switched = read(root, SECOND)
        write(root, SECOND, "{")
        txn.switch(bindings)
        assertFailsWith<IllegalStateException> { txn.restore() }
        assertEquals(record("a", "profile/main"), read(root, AGENT), "nothing is restored halfway")
        write(root, SECOND, switched)
        txn.restore()
        assertEquals(record("a", "openai/main"), read(root, AGENT))
        assertEquals(record("a", "openai/other"), read(root, SECOND))
    }

    @Test
    fun keepsUndoWhenRecordBecomesUnreadableDuringRestore(): Unit = fixture { root ->
        transaction(root).switch(bindings)
        val switched = read(root, SECOND)
        val journal = root.resolve("profile-undo-YQ.json")
        var checks = 0
        val restoring = transaction(root) {
            if (++checks == 2) write(root, SECOND, "{")
            false
        }

        assertFailsWith<IllegalStateException> { restoring.restore() }
        assertTrue(Files.exists(journal))
        assertEquals(record("a", "openai/main"), read(root, AGENT))
        write(root, SECOND, switched)
        assertEquals(1, transaction(root).restore())
        assertEquals(record("a", "openai/other"), read(root, SECOND))
        assertTrue(Files.notExists(journal))
    }

    @Test
    fun aRewrittenSpellingOfTheSameModelIsRestored(): Unit = fixture { root ->
        val txn = transaction(root)
        txn.switch(bindings)
        write(root, AGENT, read(root, AGENT).replace("profile/main", "profile\\/main"))
        txn.switch(bindings)
        assertEquals(3, txn.restore())
        assertEquals(record("a", "openai/main"), read(root, AGENT))
    }

    @Test
    fun aDeletedConversationDoesNotBlockTheOthers(): Unit = fixture { root ->
        val txn = transaction(root)
        txn.switch(bindings)
        root.resolve("backend/$SECOND").parent.toFile().deleteRecursively()
        txn.restore()
        assertEquals(record("a", "openai/main"), read(root, AGENT))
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

    @Test
    fun replansNewConversationAndRestoresBoth(): Unit = fixture { root ->
        val txn = transaction(root)
        txn.switch(bindings)
        write(root, NEW, record("a", "openai/main"))
        txn.switch(bindings)
        assertEquals(record("a", "profile/main"), read(root, NEW))
        txn.restore()
        assertEquals(record("a", "openai/main"), read(root, AGENT))
        assertEquals(record("a", "openai/main"), read(root, NEW))
    }

    @Test
    fun laterEditsDoNotBlockAndRepeatSwitchRestoresLatestHandle(): Unit = fixture { root ->
        val txn = transaction(root)
        txn.switch(bindings)
        write(root, SECOND, record("a", "profile/personal"))
        write(root, DEFAULT, record("a", "openai/other"))
        txn.switch(bindings)
        assertEquals(record("a", "profile/other"), read(root, DEFAULT))
        txn.restore()
        assertEquals(record("a", "profile/personal"), read(root, SECOND))
        assertEquals(record("a", "openai/other"), read(root, DEFAULT))
    }

    @Test
    fun resumesAfterLastWriteBeforeCompletionMark(): Unit = fixture { root ->
        val interrupted = transaction(root) { read(root, SECOND) == record("a", "profile/other") }
        assertFailsWith<IllegalStateException> { interrupted.switch(bindings) }
        assertEquals(record("a", "profile/other"), read(root, SECOND))
        val txn = transaction(root)
        txn.switch(bindings)
        write(root, NEW, record("a", "openai/main"))
        txn.switch(bindings)
        assertEquals(record("a", "profile/main"), read(root, NEW))
    }

    @Test
    fun preservesEscapedSlashAndCrlfOnRestore(): Unit = fixture { root ->
        val escaped = record("a", "openai/main").replace("openai/main", "openai\\/main") + "\r\n"
        write(root, AGENT, escaped)
        val txn = transaction(root)
        txn.switch(bindings)
        assertEquals(escaped.replace("openai\\/main", "profile/main"), read(root, AGENT))
        txn.restore()
        assertEquals(escaped, read(root, AGENT))
    }

    @Test
    fun refusesMismatchedChoiceBusyAndNotHeld(): Unit = fixture { root ->
        val original = read(root, AGENT)
        assertFailsWith<IllegalArgumentException> {
            transaction(root).switch(bindings, mapOf("openai/main" to "profile/other"))
        }
        assertFailsWith<IllegalStateException> { transaction(root) { true }.switch(bindings) }
        assertFailsWith<IllegalStateException> {
            AgentProfileTransaction(root, AgentId("a"), heldHere = { false }, busy = { false }).switch(bindings)
        }
        assertEquals(original, read(root, AGENT))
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
        const val NEW = "conversations/Y29udmVyc2F0aW9uOm5ldw/conversation.json"
        const val FOREIGN = "conversations/ZGVmYXVsdDpi/conversation.json"
    }
}
