package ca.oculair.baken.data.node.carrier

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.core.CoreNodeId

internal object HolderRequestCodec {
    private val nodeId = Regex("[0-9a-f]{64}")

    fun encode(frame: HolderTurnFrame.Request): String = with(frame) {
        val header = "$id\n$agent\n$conversation\n$epoch\n${claimant.hex}\n$createdAtMillis"
        if (clientMessageId == null) "request\n$header\n$text" else "request-chat\n$header\n$clientMessageId\n$text"
    }

    fun decode(requestId: RequestId, payload: String, chat: Boolean): HolderTurnFrame.Request? {
        val size = if (chat) 7 else 6
        val parts = payload.split('\n', limit = size)
        if (parts.size != size || !validIds(parts)) return null
        val epoch = parts[2].toULongOrNull()?.takeIf { it.toString() == parts[2] } ?: return null
        val created = timestamp(parts[4])
        val text = parts.last()

        val clientId = if (chat) parts[5].takeIf(::validHolderReason)?.let(::RequestId) else null
        if (created == null || !validRequest(chat, clientId, parts[3], text)) return null
        return HolderTurnFrame.Request(requestId, AgentId(parts[0]), ConversationId(parts[1]), epoch,
            CoreNodeId(parts[3]), text, created, clientId)
    }

    private fun timestamp(value: String) = value.toLongOrNull()?.takeIf { it > 0 && it.toString() == value }

    private fun validIds(parts: List<String>) = parts.take(2).all(holderWireId::matches)

    private fun validRequest(chat: Boolean, client: RequestId?, claimant: String, text: String): Boolean =
        chat == (client != null) && claimant.matches(nodeId) && validText(text)

    private fun validText(text: String) = text.isNotBlank() && validHolderText(text)
}
