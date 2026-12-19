package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Keep host order deterministic even when all agent files were written within one filesystem tick. */
internal fun writeContractBlocks(backend: File, agents: JsonArray) {
    val segment = Regex("[A-Za-z0-9_-]+")
    agents.forEachIndexed { index, item ->
        val record = item.jsonObject
        val agent = record.getValue("agent_id").jsonPrimitive.content
        require(segment.matches(agent))
        LocalBackendFixtureStore.writeAgent(backend, agent, name = agent)
        val modified = FIRST_AGENT_MTIME_MS - index * MTIME_STEP_MS
        check(File(backend, "agents/$agent.json").setLastModified(modified))
        record.getValue("blocks").jsonObject.forEach { (label, value) ->
            require(segment.matches(label))
            LocalBackendFixtureStore.writeBlock(backend, agent, label, value.jsonPrimitive.content)
        }
    }
}

/**
 * Only replace the native App Server. Each exchange checks the complete outgoing command except
 * for its generated request ID. A denied mutation must stop at the owner lookup.
 */
internal fun contractCronClient(calls: Iterator<JsonElement>): AppServerClient = Proxy.newProxyInstance(
    AppServerClient::class.java.classLoader, arrayOf(AppServerClient::class.java),
) { _, method, args ->
    if (!calls.hasNext()) fail("Unexpected native call: ${method.name}")
    val step = calls.next().jsonObject
    val command = args[0] as? AppServerCommand ?: fail("Unexpected native method: ${method.name}")
    val sent = AppServerProtocol.json.parseToJsonElement(AppServerProtocol.encodeCommand(command)).jsonObject
    val requestId = sent.getValue("request_id").jsonPrimitive
    assertTrue(requestId.content.isNotBlank())
    assertEquals(step.getValue("command").jsonObject, JsonObject(sent - "request_id"), method.name)
    val response = JsonObject(step.getValue("response").jsonObject + ("request_id" to requestId))
    AppServerProtocol.decodeFrame(response.toString()).frame.also { frame ->
        assertEquals(response.getValue("type").jsonPrimitive.content, frame.type, "Invalid native fixture response")
    }
} as AppServerClient

private const val FIRST_AGENT_MTIME_MS = 1_700_000_000_000L
private const val MTIME_STEP_MS = 2_000L
