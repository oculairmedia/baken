package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.TrackedRuntimeTurnControl
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking

class HostMoveActivityTest {
    @Test
    fun coldAndLaterAutonomousWorkBlockMove(): Unit = runBlocking {
        val dir = Files.createTempDirectory("host-move").toFile()
        try {
            dir.resolve("agents").mkdir()
            listOf("a", "b").forEach { dir.resolve("agents/$it.json").writeText("""{"id":"$it"}""") }
            val running = dir.resolve("running").apply { createNewFile() }
            val server = launch(dir)
            try {
                val url = server.inputStream.bufferedReader().readLine().substringAfter("Listening on ")
                val registry = TurnLedgerRegistry().apply {
                    moveProbe = { HostMoveActivity.open(dir, url, "test", it, server::isAlive) }
                }
                val control = TrackedRuntimeTurnControl(registry)
                val agent = AgentId("a")
                assertFalse(control.quiesce(agent, 2.seconds))
                assertTrue(dir.resolve("answered-a-default").exists())
                running.delete()
                val delayed = dir.resolve("delay-default").apply { createNewFile() }
                assertFalse(control.quiesce(agent, 1.seconds))
                delayed.delete()
                assertTrue(control.quiesce(agent, 5.seconds))
                control.checkpoint(agent)
                running.createNewFile()
                kotlin.test.assertFailsWith<IllegalStateException> { control.checkpoint(agent) }
                assertFalse(dir.resolve("answered-b-default").exists())
            } finally {
                server.destroyForcibly().waitFor()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun launch(dir: File): Process {
        dir.resolve("token").writeText("test")
        dir.resolve("server.cjs").writeBytes(checkNotNull(javaClass.getResourceAsStream("/joined-server.cjs")).use { it.readBytes() })
        return ProcessBuilder("node", "server.cjs", "--listen", "ws://127.0.0.1:0", "--ws-token-file", "token")
            .directory(dir).apply { environment()["LETTA_LOCAL_BACKEND_DIR"] = dir.path }.start()
    }
}
