package ca.oculair.baken.cli.commands

import ca.oculair.baken.appserver.AppServerServeSpec
import ca.oculair.baken.appserver.AppServerServeSpecException
import ca.oculair.baken.appserver.buildAppServerServeCommand
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * Wiring check that `:cli` resolves the shared serve-spec builder (audit P1.6).
 * Comprehensive argument/validation coverage lives in `:sharedLogic`'s
 * `AppServerServeSpecTest`.
 */
class AppServerServeCommandTest {
    @Test
    fun `resolves shared builder for a default loopback command`() {
        val command = buildAppServerServeCommand(AppServerServeSpec())

        assertEquals(
            listOf("letta", "app-server", "--listen", "ws://127.0.0.1:4500"),
            command,
        )
    }

    @Test
    fun `invalid auth mode fails before launching process`() {
        assertThrows(AppServerServeSpecException::class.java) {
            buildAppServerServeCommand(AppServerServeSpec(wsAuth = "basic"))
        }
    }
}
