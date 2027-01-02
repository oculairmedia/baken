package ca.oculair.baken.data.secrets.client

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.secrets.AgentSecretKeys
import ca.oculair.baken.data.secrets.request.SecretRequestMethods
import ca.oculair.baken.data.secrets.request.SecretRequestRecord
import ca.oculair.baken.data.secrets.wire.SecretRequestRouteWire
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Whether an agent can use a value under [name]: letters, digits and `_`, not starting with a digit. */
fun isAgentSecretName(name: String): Boolean = AgentSecretKeys.isValid(name)

/**
 * Asks the host for an owner-initiated request for [agentId] under [name]. Null when the host
 * refused, did not answer, or answered with a request for another agent or name.
 */
suspend fun IChannelTransport.giveAgentSecret(agentId: AgentId, name: String): SecretRequestRecord? = secretLink().give(agentId, name)

internal suspend fun SecretRequestLink.give(agentId: AgentId, name: String): SecretRequestRecord? {
    if (SecretRequestRouteWire.CAPABILITY !in hostCapabilities) return null
    val body = buildJsonObject {
        put("agentId", agentId.value)
        put(SecretRequestRouteWire.FIELD_NAME, name)
    }
    val record = runCatchingCancellable { call(SecretRequestMethods.GIVE, body.toString()).record() }.getOrNull()
    return record?.takeIf { it.isFor(agentId, name) }
}

private fun AppServerInboundFrame.AdminRpcResponse.record(): SecretRequestRecord {
    check(success) { "The host refused the request" }
    return LettaJson.wire.decodeFromJsonElement(SecretRequestRecord.serializer(), checkNotNull(result))
}

private fun SecretRequestRecord.isFor(agentId: AgentId, name: String): Boolean {
    val storedName = details.target.item.value.substringAfterLast('/')
    return (details.requestingAgent to storedName) == (agentId to AgentSecretKeys.normalize(name))
}
