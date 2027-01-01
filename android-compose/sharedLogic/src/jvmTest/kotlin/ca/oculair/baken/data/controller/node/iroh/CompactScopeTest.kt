package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.compaction.ConversationCompactRpc
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class CompactScopeTest {
    @Test
    fun scopedProbeDeniedBeforeLookup() = runTest {
        var handled = 0
        val router = AdminRpcRouter()
        router.register(ConversationCompactRpc.METHOD) { JsonPrimitive(++handled) }
        val scoped = AdminRpcRequestContext(authenticated = true, authorizedAgentIds = setOf("agent-2"))
        val probe = buildJsonObject { put("check_agent", "agent-1"); put("operation", "op") }
        val invocation = AdminRpcInvocation("t", ConversationCompactRpc.METHOD, probe, scoped)
        val denied = router.dispatch(invocation)
        assertEquals(AgentScopeGuard.DENIED, Json.parseToJsonElement(denied).jsonObject.getValue("error").jsonPrimitive.content)
        val command = buildJsonObject { put("agent_id", "agent-1"); put("operation", "op") }
        router.dispatch(invocation.copy(params = command, context = AdminRpcRequestContext.Authenticated))
        assertEquals(1, handled)
        assertEquals(denied, router.dispatch(invocation))
        assertEquals(denied, router.dispatch(invocation.copy(params = command)))
    }
}
