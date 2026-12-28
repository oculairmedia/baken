package ca.oculair.baken.cli.commands.runtime

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class ManagedHostPipeTest {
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
