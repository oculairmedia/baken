package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.AbortMessageResponse
import ca.oculair.baken.data.transport.appserver.AppServerRequestFailedException
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.MutableStateFlow
import ca.oculair.baken.data.transport.appserver.AppServerInfoData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal fun stopParams(turn: String? = "T") = buildJsonObject {
    put("agent_id", "a")
    put("conversation_id", "c")
    put("key", "k1")
    put("op", "stop")
    turn?.let { put("turn", it) }
}

internal class StopClient : AppServerClient by FakeNativeClient() {
    override val currentConnection: AppServerClient get() = this
    override val serverInfo = MutableStateFlow<AppServerInfoData?>(
        AppServerInfoData(
            capabilities = buildJsonObject { put("turn_authority_v1", true) },
        ),
    )
    val commands = mutableListOf<AppServerCommand.AbortMessage>()
    var reply: AbortMessageResponse? = AbortMessageResponse("", AppServerRuntimeScope("a", "c"), true, true)

    override suspend fun abort(command: AppServerCommand.AbortMessage): AbortMessageResponse {
        commands.add(command)
        return reply?.copy(requestId = requireNotNull(command.requestId))
            ?: throw AppServerRequestFailedException(IllegalStateException("disconnected"))
    }

    fun router() = AdminRpcRouter().also { ConversationAdminHandlers.register(it, NativeReadTiers(nativeClient = this)) }
}

class TurnCommandTest {
    private val client = StopClient()
    private val router = client.router()
    private val allowed = AdminRpcRequestContext(true, setOf("c"), setOf("a"), grantedCapabilities = setOf("chat.send"))

    private suspend fun call(context: AdminRpcRequestContext = allowed, params: JsonObject = stopParams()): JsonObject {
        val request = AdminRpcInvocation("outer", "turn.command", params, context)
        val frame = Json.parseToJsonElement(router.dispatch(request)).jsonObject
        assertEquals(JsonPrimitive("outer"), frame["request_id"])
        return frame
    }

    @Test
    fun unsupportedStopReturnsRejectedWithoutSending() = runTest {
        client.serverInfo.value = null
        assertEquals(Json.parseToJsonElement("""{"key":"k1","status":"rejected","code":"unsupported"}"""), call()["result"])
        assertTrue(client.commands.isEmpty())
    }

    @Test
    fun repeatedStopForwardsAgainAndReturnsCurrentOutcome() = runTest {
        val accepted = requireNotNull(client.reply)
        val refused = accepted.copy(aborted = false)
        suspend fun expect(reply: AbortMessageResponse?, result: String) {
            client.reply = reply
            assertEquals(Json.parseToJsonElement(result), call()["result"])
        }
        expect(accepted, """{"key":"k1","status":"accepted"}""")
        expect(refused.copy(reason = "stale_turn"), """{"key":"k1","status":"rejected","code":"stale_turn"}""")
        expect(refused, """{"key":"k1","status":"rejected","code":"not_stopped"}""")
        expect(refused.copy(success = false, error = "private"), """{"key":"k1","status":"rejected","code":"abort_failed"}""")
        expect(null, """{"key":"k1","status":"pending"}""")
        assertEquals(5, client.commands.map { it.requestId }.distinct().size)
        client.commands.forEach {
            assertEquals("T", it.turnId?.value)
            assertEquals(accepted.runtime, it.runtime)
            assertNull(it.runId)
        }
    }

    @Test
    fun scopedRefusalsSendNothing() = runTest {
        listOf(
            allowed.copy(authenticated = false),
            allowed.copy(grantedCapabilities = setOf("chat.read")),
            allowed.copy(authorizedConversationIds = setOf("other")),
            allowed.copy(authorizedAgentIds = setOf("other")),
        ).forEach { assertEquals(JsonPrimitive(AgentScopeGuard.DENIED), call(it)["error"]) }
        assertTrue(client.commands.isEmpty())
    }

    @Test
    fun missingOrBlankTurnCannotAbort() = runTest {
        listOf(null, "  ").forEach {
            assertEquals(JsonPrimitive("invalid_turn"), call(params = stopParams(it))["error"])
        }
        assertTrue(client.commands.isEmpty())
    }
}
