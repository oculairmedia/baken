package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

class JoinedNodeTest {
    @Test
    fun bundledSmoke(): Unit {
        val dir = File(System.getProperty("joined.smoke.bundle", ""))
        assumeTrue("Set joined.smoke.bundle to the staged Windows runtime directory", dir.isDirectory)
        val home = Files.createTempDirectory("joined smoke")
        try {
            JoinedRoot.open(home, true).use { root ->
                val bundle = JoinedBundle(root, dir.resolve("node.exe"), dir.resolve("node_modules/@letta-ai/letta-code/letta.js"))
                val agent = AgentId("agent-local-11111111-1111-4111-8111-111111111111")
                val key = java.util.Base64.getUrlEncoder().withoutPadding()
                val agents = Files.createDirectories(root.backend.resolve("agents"))
                val agentFile = key.encodeToString(agent.value.toByteArray()) + ".json"
                Files.writeString(agents.resolve(agentFile), """{"id":"${agent.value}","name":"Smoke"}""")
                val folder = key.encodeToString("default:${agent.value}".toByteArray())
                val conversation = Files.createDirectories(root.backend.resolve("conversations").resolve(folder))
                Files.writeString(conversation.resolve("conversation.json"), """{"id":"default","agent_id":"${agent.value}"}""")
                val registry = TurnLedgerRegistry()
                bundle.launch(emptyMap(), registry).use {
                    assertTrue(it.isAlive)
                    waitUntil { !registry.serverBusy(agent) }
                }
            }
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test
    fun supervision(): Unit = fixture { root, node, script ->
        val registry = TurnLedgerRegistry()
        val runtime = JoinedNode(root, node, script)
        val backend = root.home.toFile()
        runtime.start(emptyMap(), registry).use { child ->
            waitUntil { registry.serverBusy(AgentId("a")) }
            assertTrue(backend.resolve("isolated").readText().toBoolean())
            backend.resolve("crash").createNewFile()
            waitUntil { !child.isAlive }
        }
        backend.resolve("crash").delete()
        val grandchild = runtime.start(emptyMap(), registry).use {
            waitUntil { registry.serverBusy(AgentId("a")) }
            ProcessHandle.of(backend.resolve("grandchild").readText().toLong()).orElseThrow()
        }
        assertTrue(!grandchild.isAlive)
        assertTrue(root.backend.toFile().listFiles()?.isEmpty() == true)
    }

    @Test
    fun readinessDeadline(): Unit = fixture { root, node, script ->
        root.home.resolve("stall").toFile().createNewFile()
        assertFails { JoinedNode(root, node, script).start(emptyMap(), TurnLedgerRegistry(), 1000) }
    }

    private fun fixture(test: (JoinedRoot, File, File) -> Unit) {
        val node = File(System.getProperty("joined.test.node", ""))
        assumeTrue("Requires Windows and -Djoined.test.node=<absolute node.exe>", node.isFile && node.isAbsolute)
        val dir = Files.createTempDirectory("joined test")
        try {
            JoinedRoot.open(dir, true).use { root ->
                val script = dir.resolve("server.cjs").toFile()
                script.writeBytes(checkNotNull(javaClass.getResourceAsStream("/joined-server.cjs")).use { it.readBytes() })
                test(root, node, script)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun waitUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!done()) {
            check(System.nanoTime() < deadline)
            Thread.sleep(25)
        }
    }
}
