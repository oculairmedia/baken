package ca.oculair.baken.data.node.carrier

import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.transport.appserver.STARTUP_READS_FIELD
import ca.oculair.baken.data.transport.appserver.STARTUP_READ_METHODS
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Negative hints only, scoped to one authenticated link. Older nodes do not send the field. */
internal class StartupReadGrants(auth: JsonObject) {
    private val denied = MutableStateFlow(STARTUP_READ_METHODS - advertised(auth))

    fun refusal(method: String, requestId: RequestId): NodeFrame? {
        if (method !in denied.value) return null
        return NodeFrame(buildJsonObject {
            put(NodeCarrierWire.TYPE, NodeCarrierWire.ADMIN_RPC_RESPONSE)
            put(NodeCarrierWire.REQUEST_ID, requestId.value)
            put(NodeCarrierWire.SUCCESS, false)
            put(NodeCarrierWire.ERROR, "forbidden")
        })
    }

    fun observe(method: String, answer: JsonObject) {
        if (method !in STARTUP_READ_METHODS) return
        if (answer[NodeCarrierWire.SUCCESS] != JsonPrimitive(false)) return
        if (answer[NodeCarrierWire.ERROR] != JsonPrimitive("forbidden")) return
        // A scope denial says nothing about another request for the same method.
        val capability = answer["capability"] as? JsonPrimitive ?: return
        if (capability.isString && capability.content.isNotBlank()) denied.update { it + method }
    }

    private fun advertised(auth: JsonObject): Set<String> {
        val raw = auth[STARTUP_READS_FIELD] ?: return STARTUP_READ_METHODS
        val names = raw as? JsonArray ?: return emptySet()
        if (names.any { it !is JsonPrimitive || !it.isString }) return emptySet()
        return names.map { (it as JsonPrimitive).content }.toSet()
    }
}
