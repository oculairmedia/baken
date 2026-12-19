package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.model.MessageCreate
import ca.oculair.baken.data.model.MessageCreateRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The single outbound user message a [MessageCreateRequest] carries on the
 * send path: plain text, the client otid, and (when multimodal) the raw
 * Letta content-parts array preserved byte-for-byte for the transport.
 *
 * Extracted from [ca.oculair.baken.data.repository.iroh.IrohAdminRpcChatGateway]'s
 * private decoder so the desktop App Server gateway can decode the same
 * [MessageCreateRequest] shape [ca.oculair.baken.data.timeline.TimelineOutboundSendProcessor]
 * builds without reimplementing the JSON unwrapping.
 */
data class OutboundMessageCreate(
    val text: String,
    val otid: String?,
    val contentParts: JsonArray?,
) {
    companion object {
        fun decode(request: MessageCreateRequest): OutboundMessageCreate {
            val element = request.messages?.firstOrNull()
                ?: return OutboundMessageCreate(text = request.input.orEmpty(), otid = null, contentParts = null)
            val create = lettaWireJson.decodeFromJsonElement(MessageCreate.serializer(), element)
            return when (val content = create.content) {
                is JsonPrimitive -> OutboundMessageCreate(
                    text = content.contentOrNull.orEmpty(),
                    otid = create.otid,
                    contentParts = null,
                )
                is JsonArray -> OutboundMessageCreate(
                    text = content.firstTextPart().orEmpty(),
                    otid = create.otid,
                    contentParts = content,
                )
                else -> OutboundMessageCreate(text = "", otid = create.otid, contentParts = null)
            }
        }

        private fun JsonArray.firstTextPart(): String? = asSequence()
            .filterIsInstance<JsonObject>()
            .firstOrNull { (it["type"] as? JsonPrimitive)?.contentOrNull == "text" }
            ?.let { (it["text"] as? JsonPrimitive)?.contentOrNull }
    }
}
