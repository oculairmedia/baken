package ca.oculair.baken.data.controller.reconnect

import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

class ExternalToolRegistrarTest {
    @Test
    fun noOpRegistrarDoesNotThrow() = runTest {
        val registrar = NoOpExternalToolRegistrar()

        val runtime = AppServerRuntimeScope(
            agentId = "agent-1",
            conversationId = "conv-1",
        )

        // Should not throw
        registrar.reRegisterAll(runtime)
    }
}
