package ca.oculair.baken.cli.commands.runtime

import ca.oculair.baken.data.node.managed.ManagedHostBind
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

internal class ManagedHostPipeTest {
    @Test
    fun explicitBindRequiresNumericAddressAndDistinctFixedPorts(): Unit {
        ManagedHostBind("192.0.2.10", 7701, 7702)
        assertThrows(IllegalArgumentException::class.java) { ManagedHostBind("localhost", 7701, 7702) }
        assertThrows(IllegalArgumentException::class.java) { ManagedHostBind("192.0.2.10", 0, 7702) }
        assertThrows(IllegalArgumentException::class.java) { ManagedHostBind("192.0.2.10", 7701, 7701) }
    }

    @Test
    fun stopAndEofEndThePipe(): Unit = runBlocking {
        val output = mutableListOf<String>()
        runManagedHostPipe("unknown\nstatus\nstop\nignored\n".byteInputStream(), { output += it }) {
            if (it == "status") "phase=EMPTY\nok" else "refused: unknown command"
        }
        assertEquals(listOf("refused: unknown command", "phase=EMPTY\nok", "ok"), output)
        runManagedHostPipe("".byteInputStream(), { error("Unexpected response") }) { error("Unexpected command") }
    }
}
