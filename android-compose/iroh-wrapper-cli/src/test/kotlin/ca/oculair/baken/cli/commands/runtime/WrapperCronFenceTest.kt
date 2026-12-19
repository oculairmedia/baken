package ca.oculair.baken.cli.commands.runtime

import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import ca.oculair.baken.data.serialization.LettaJson
import java.io.File
import java.net.InetAddress
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

/** runtime-host-v1 RH-3b.1 on the Linux wrapper: an opted-in host fences cron turns before its core runs. */
class WrapperCronFenceTest {
    @Test
    @Timeout(30)
    fun anOptedInHostAnnouncesItsFenceAndSkipsCronTurnsUntilItsCoreRuns(@TempDir root: File) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val backend = root.resolve("backend").apply { mkdirs() }
        val server = LocalAppServerHost(
            launcher = LocalAppServerLauncher { _, _, _ -> error("unexpected child launch") },
            launch = { error("unexpected launch") },
            readyz = { false },
            scope = scope,
        )
        val host = AlwaysOnCore(
            scope, WrapperCoreBindings(server, backend, "letta", null), root.resolve("store"),
            root.resolve("no-library.so"), PlatformSignals(flowOf(true), emptyFlow()),
        )
        val announcement = File(backend, ".baken-cron-fence.json")
        try {
            val announced = LettaJson.wire.parseToJsonElement(announcement.readText()).jsonObject
            val port = announced.getValue("port").jsonPrimitive.content.toInt()
            val token = announced.getValue("token").jsonPrimitive.content
            assertEquals(ProcessHandle.current().pid(), announced.getValue("pid").jsonPrimitive.content.toLong())

            val request = """{"op":"cron_fence_v1","token":"$token","session":"s1","action":"admit",""" +
                """"agent_id":"agent-alpha","occurrence_ids":["task@1"]}"""
            assertEquals("""{"decision":"skip","reason":"placement_unavailable"}""", exchange(port, request))
        } finally {
            host.shutdown()
            scope.cancel()
        }
        assertFalse(announcement.exists(), "shutdown withdraws the announcement")
    }

    private fun exchange(port: Int, line: String): String =
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().write((line + "\n").encodeToByteArray())
            socket.getInputStream().bufferedReader().readLine()
        }
}
