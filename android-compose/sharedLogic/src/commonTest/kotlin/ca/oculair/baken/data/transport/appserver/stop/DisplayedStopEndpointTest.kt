package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.AdminRpcResponse
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class DisplayedStopEndpointTest {
    private var response: AdminRpcResponse? = null
    private var request = ""
    private val channel = object : NoOpChannelTransport() {
        override suspend fun adminRpc(method: String, path: String, body: String?): AdminRpcResponse {
            request = "$method$path:$body"
            return checkNotNull(response)
        }
    }

    private suspend fun stop() = ChannelStopEndpoint(channel) { _, _ -> }.stop(
        AgentId("a"), ConversationId("c"), AppServerTurnId("T"), RequestId("k1"),
    )

    private fun reply(status: String, key: String = "k1", code: String? = null) {
        response = AdminRpcResponse("outer", true, buildJsonObject {
            put("status", status)
            put("key", key)
            code?.let { put("code", it) }
        })
    }

    @Test fun exactCommand() = runTest {
        reply("accepted")
        stop()
        assertEquals("""turn.command:{"agent_id":"a","conversation_id":"c","key":"k1","op":"stop","turn":"T"}""", request)
    }

    @Test fun accepted() = runTest {
        reply("accepted")
        assertEquals(StopAnswer.Accepted, stop())
    }

    @Test fun uncertain() = runTest {
        reply("pending")
        assertEquals(StopAnswer.Pending, stop())
    }

    @Test fun lost() = runTest { assertEquals(StopAnswer.Pending, stop()) }

    @Test fun wrongKey() = runTest {
        reply("accepted", "wrong")
        assertEquals(StopAnswer.Pending, stop())
    }

    @Test fun malformed() = runTest {
        response = AdminRpcResponse("outer", true)
        assertEquals(StopAnswer.Pending, stop())
        reply("rejected")
        assertEquals(StopAnswer.Pending, stop())
        reply("other")
        assertEquals(StopAnswer.Pending, stop())
    }

    @Test fun stale() = runTest {
        reply("rejected", code = "stale_turn")
        assertEquals(StopAnswer.Stale, stop())
    }

    @Test fun refused() = runTest {
        for (code in listOf("not_stopped", "unsupported", "abort_failed", "other")) {
            reply("rejected", code = code)
            assertEquals(StopAnswer.Refused(code), stop())
        }
    }

    @Test fun outerRefusal() = runTest {
        response = AdminRpcResponse("outer", false, error = "denied")
        assertEquals(StopAnswer.Refused("denied"), stop())
    }
}
