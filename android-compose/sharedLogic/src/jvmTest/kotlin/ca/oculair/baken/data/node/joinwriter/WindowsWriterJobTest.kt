package ca.oculair.baken.data.node.joinwriter

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsWriterJobTest {
    @Test
    fun exitingChildTerminatesGrandchild() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        val root = Files.createTempDirectory("writer job ")
        try {
            val shell = Path.of(System.getenv("SystemRoot"), "System32", "cmd.exe")
            val script = root.resolve("spawn.cmd")
            Files.writeString(script, "start /b ping.exe -t 127.0.0.1 >nul\r\nexit /b\r\n")
            val env = mapOf("SystemRoot" to System.getenv("SystemRoot"))
            WindowsWriterJob.start(shell, listOf("/d", "/c", "spawn.cmd"), root, env).use {
                assertTrue(it.awaitStopped())
                assertFalse(it.alive())
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
