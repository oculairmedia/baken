package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

class JoinedActivityTest {
    @Test
    fun waitsForEveryScope(): Unit = observe(setup = {
        conversation("other", "a")
        resolve("delay-other").createNewFile()
    }) { backend, busy ->
        await { backend.resolve("answered-default").exists() && backend.resolve("requested-other").exists() }
        assertTrue(busy("a"))
        backend.resolve("delay-other").delete()
        await { !busy("a") }
    }

    @Test
    fun alreadyRunning(): Unit = observe(setup = { resolve("running").createNewFile() }) { backend, busy ->
        await { backend.resolve("answered-default").exists() }
        repeat(10) {
            assertTrue(busy("a"))
            Thread.sleep(25)
        }
        backend.resolve("running").delete()
        await { !busy("a") }
    }

    @Test
    fun retriesMissingAnswer(): Unit = observe(setup = { resolve("omit-default").createNewFile() }) { backend, busy ->
        await { backend.resolve("omitted-default").exists() }
        assertTrue(busy("a"))
        await(seconds = 18) { !busy("a") }
    }

    @Test
    fun reconnectsAfterDecodeFailure(): Unit = observe { backend, busy ->
        await { !busy("a") }
        backend.resolve("delay-default").createNewFile()
        backend.resolve("bad-frame").createNewFile()
        await { busy("a") }
        await { backend.resolve("connections").readText() == "2" }
        assertTrue(busy("a"))
        backend.resolve("delay-default").delete()
        await { !busy("a") }
    }

    @Test
    fun discoversLaterAgent(): Unit = observe { backend, busy ->
        await { !busy("a") }
        assertTrue(busy("b"))
        backend.conversation("later", "b")
        await { !busy("b") }
    }

    @Test
    fun realIdsAndUnreadableNeighbors(): Unit = observe(setup = {
        conversation("actual", "a", key = "legacy-folder-id")
        conversation("fallback", "a", writeId = false)
        folder("default:blocked").mkdirs()
        folder("conversation:unowned").apply {
            mkdirs()
            resolve("conversation.json").writeText("{")
        }
        agentRecord("blocked")
    }) { backend, busy ->
        await { !busy("a") && backend.resolve("answered-default").exists() }
        assertTrue(backend.resolve("answered-actual").exists())
        assertTrue(backend.resolve("answered-fallback").exists())
        assertTrue(busy("blocked"))
    }

    @Test
    fun agentWithoutChat(): Unit = observe(setup = { agentRecord("new-agent") }) { backend, busy ->
        await { !busy("new-agent") && backend.resolve("answered-new-agent-default").exists() }
        assertTrue(busy("unknown"))
    }

    @Test
    fun syncsHundredScopesWithoutTickPacing(): Unit = observe(setup = {
        repeat(100) { conversation("conv-$it", "a") }
    }) { backend, busy ->
        await(seconds = 4) {
            !busy("a") && (0 until 100).all { backend.resolve("answered-conv-$it").exists() }
        }
    }

    @Test
    fun dropsDeletedScope() {
        val clock = java.util.concurrent.atomic.AtomicLong()
        observe(scanClockNanos = clock::get, setup = {
            conversation("removed", "a")
            resolve("delay-removed").createNewFile()
        }) { backend, busy ->
            await { backend.resolve("requested-removed").exists() }
            assertTrue(busy("a"))
            assertTrue(backend.folder("conversation:removed").deleteRecursively())
            clock.set(java.util.concurrent.TimeUnit.SECONDS.toNanos(5))
            await { !busy("a") }
        }
    }

    @Test
    fun observesUndiscoveredTurn(): Unit = observe { backend, busy ->
        await { !busy("a") }
        backend.resolve("delay-unlisted").createNewFile()
        backend.resolve("announce-unlisted").createNewFile()
        await { backend.resolve("requested-unlisted").exists() }
        assertTrue(busy("a"))
        backend.resolve("delay-unlisted").delete()
        await { backend.resolve("answered-unlisted").exists() }
        assertTrue(busy("a"))
        backend.resolve("finish-unlisted").createNewFile()
        await { !busy("a") }
    }

    @Test
    fun returnsOwnedChildWhenTokenDeletionFails(): Unit = fixture { root, node, script ->
        val registry = TurnLedgerRegistry()
        val joined = JoinedNode(root, node, script, deleteToken = {
            throw java.nio.file.AccessDeniedException(it.toString())
        })
        joined.start(emptyMap(), registry).use { assertTrue(it.isAlive) }
    }

    private fun observe(
        setup: File.() -> Unit = {}, scanClockNanos: () -> Long = System::nanoTime, test: (File, (String) -> Boolean) -> Unit,
    ): Unit =
        fixture { root, node, script ->
            val backend = root.backend.toFile()
            backend.conversation("default", "a")
            backend.setup()
            val registry = TurnLedgerRegistry()
            JoinedNode(root, node, script, scanClockNanos = scanClockNanos).start(emptyMap(), registry).use {
                test(backend) { registry.serverBusy(AgentId(it)) }
            }
        }

    private fun File.conversation(id: String, agent: String, key: String = id, writeId: Boolean = true) {
        val scope = folder(if (id == "default") "default:$agent" else "conversation:$key")
        scope.mkdirs()
        val idField = if (writeId) ", \"id\":\"$id\"" else ""
        scope.resolve("conversation.json").writeText("""{"agent_id":"$agent"$idField}""")
    }

    private fun File.folder(key: String) = resolve("conversations/${encode(key)}")

    private fun File.agentRecord(id: String) {
        resolve("agents").mkdirs()
        resolve("agents/${encode(id)}.json").writeText("""{"id":"$id"}""")
    }

    private fun encode(key: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray())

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

    private fun await(seconds: Long = 5, done: () -> Boolean): Unit {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!done()) {
            check(System.nanoTime() < deadline) { "Joined activity did not reach the expected state" }
            Thread.sleep(25)
        }
    }
}
