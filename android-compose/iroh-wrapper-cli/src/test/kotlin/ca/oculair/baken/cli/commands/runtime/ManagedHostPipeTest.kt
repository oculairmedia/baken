package ca.oculair.baken.cli.commands.runtime

import ca.oculair.baken.data.node.managed.ManagedHostBind
import ca.oculair.baken.data.node.managed.managedDefaultBind
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

internal class ManagedHostPipeTest {
    @Test
    fun relayChangesOnlyTheUnspecifiedBind(): Unit {
        assertEquals("127.0.0.1:0", managedDefaultBind(false))
        assertEquals("0.0.0.0:0", managedDefaultBind(true))
    }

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
