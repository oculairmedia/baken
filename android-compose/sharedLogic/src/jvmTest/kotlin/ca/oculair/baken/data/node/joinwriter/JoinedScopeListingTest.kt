package ca.oculair.baken.data.node.joinwriter

import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals

class JoinedScopeListingTest {
    @Test
    fun unchangedRecordsAreNotReadAgain(): Unit {
        val root = Files.createTempDirectory("joined-listing")
        try {
            val agent = Files.createDirectory(root.resolve("agents")).resolve("a.json")
            Files.writeString(agent, """{"id":"a"}""")
            var reads = 0
            val listing = JoinedScopeReader(root) { file ->
                reads++
                Files.readString(file)
            }
            assertEquals("a", listing.scan().scopes.single().agentId)
            assertEquals("a", listing.scan().scopes.single().agentId)
            assertEquals(1, reads)
            Files.writeString(agent, """{"id":"updated"}""")
            assertEquals("updated", listing.scan().scopes.single().agentId)
            assertEquals(2, reads)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun lockedRecordIsReadAgainWithoutAChange(): Unit {
        val root = Files.createTempDirectory("joined-listing")
        try {
            val name = Base64.getUrlEncoder().withoutPadding().encodeToString("default:a".toByteArray())
            val folder = Files.createDirectories(root.resolve("conversations").resolve(name))
            Files.writeString(folder.resolve("conversation.json"), """{"id":"default","agent_id":"a"}""")
            var locked = true
            val listing = JoinedScopeReader(root) { file ->
                if (locked) throw IOException("in use by another program")
                Files.readString(file)
            }
            assertEquals(setOf("a"), listing.scan().blocked)
            locked = false
            val next = listing.scan()
            assertEquals(emptySet(), next.blocked)
            assertEquals("a", next.scopes.single().agentId)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
