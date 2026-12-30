package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DisplayedStopRefreshTest {
    @Test fun refreshOnlyReadsStatus() = runTest {
        val requests = mutableListOf<AppServerCommand.Sync>()
        val client = object : AppServerClient by FakeAppServerClient() {
            override suspend fun sync(command: AppServerCommand.Sync): AppServerInboundFrame.SyncResponse {
                requests += command
                return AppServerInboundFrame.SyncResponse("check", command.runtime, true)
            }
        }
        val engine = AppServerTurnEngine(client, requestIdFactory = { "check" })
        engine.refreshDisplayedTurn(AppServerRuntimeScope("a", "default"))
        val request = requests.single()
        assertFalse(request.resumeInterruptedTurn)
        // The protocol omits resume_interrupted_turn when false, but recovery defaults to true upstream.
        val expected = AppServerProtocol.json.parseToJsonElement(
            """{"type":"sync","request_id":"check","runtime":{"agent_id":"a","conversation_id":"default"},
                "recover_approvals":false,"force_device_status":false}""",
        )
        assertEquals(expected, AppServerProtocol.json.parseToJsonElement(AppServerProtocol.encodeCommand(request)))
    }
}
