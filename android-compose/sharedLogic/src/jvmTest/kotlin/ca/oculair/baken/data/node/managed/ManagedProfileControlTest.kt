package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.model.AgentId
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

internal class ManagedProfileControlTest {
    @Test
    fun pathLinesShowOnlyConnectedPeers(): Unit {
        val peers = listOf(ca.oculair.baken.core.ffi.PeerPresence("abcdef123456", true, null),
            ca.oculair.baken.core.ffi.PeerPresence("deadbeef1234", false, null))
        assertEquals(listOf("device=abcdef12 path=unknown"), managedPathLines(peers))
    }

    @Test
    fun managedCommandResolvesEntryBeforeChangingDirectory() {
        val entry = java.io.File("./server.js")
        assertEquals(listOf("node", entry.absolutePath), managedHostCommand(java.io.File("node"), entry))
        val relative = java.io.File("tools/node")
        assertEquals(listOf(relative.absolutePath, entry.absolutePath), managedHostCommand(relative, entry))
    }

    @Test
    fun relayIdentityWaitsForBothAddresses(): Unit = runTest {
        assertEquals(null, awaitManagedIdentity(true, { null }, { "core" }))
        var attempts = 0
        assertEquals("ticket" to "core", awaitManagedIdentity(true, { "ticket" }, {
            if (++attempts > 1) "core" else null
        }))
    }

    @Test
    fun switchesAndRestoresBeforeAdoption(): Unit {
        val root = Files.createTempDirectory("managed-profiles-control").toFile()
        try {
            val agent = AgentId("a")
            val record = root.resolve("backend/agents/YQ.json")
            check(record.parentFile.mkdirs())
            val original = """{"id":"a","model":"openai/main"}"""
            record.writeText(original)
            var adopted = false
            fun control(bindings: Map<String, String>) = ManagedProfileControl(root.toPath(), bindings,
                adopted = { adopted }, held = { true }, busy = { false })
            assertEquals("refused: no model profiles installed", control(emptyMap()).answer(agent, false))
            assertEquals("refused: Missing profiles: openai/main (1)",
                control(mapOf("profile/other" to "openai/other")).answer(agent, false))
            val profiles = control(mapOf("profile/main" to "openai/main"))
            assertEquals("changed=1\nok", profiles.answer(agent, false))
            val switched = record.readText()
            record.writeText("{")
            assertEquals("refused: Cannot read 1 profile records; the undo data is kept; retry restore when readable",
                control(emptyMap()).answer(agent, true))
            record.writeText(switched)
            assertEquals("changed=1\nok", control(emptyMap()).answer(agent, true))
            assertEquals(original, record.readText())
            adopted = true
            assertEquals("refused: agent is already adopted", profiles.answer(agent, false))
        } finally {
            root.deleteRecursively()
        }
    }
}
