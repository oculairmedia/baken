package ca.oculair.baken.data.node.carrier

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.core.CoreNodeId

internal sealed interface HolderTurnFrame {
    val id: RequestId

    data class Request(
        override val id: RequestId,
        val agent: AgentId,
        val conversation: ConversationId,
        val epoch: ULong,
        val claimant: CoreNodeId,
        val text: String,
    ) : HolderTurnFrame

    data class Accepted(override val id: RequestId) : HolderTurnFrame
    data class Answer(override val id: RequestId, val text: String) : HolderTurnFrame
    data class Completed(override val id: RequestId) : HolderTurnFrame
    data class Failed(override val id: RequestId, val reason: String) : HolderTurnFrame
    data class Refused(override val id: RequestId, val reason: String) : HolderTurnFrame
}

/** LF-delimited headers in a length-bounded transport frame. Text occupies the entire tail. */
internal object HolderTurnWire {
    const val MAX_FRAME_BYTES = 65_536
    private const val MAX_TEXT_BYTES = 64_000
    private val id = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
    private val nodeId = Regex("[0-9a-f]{64}")

    fun encode(frame: HolderTurnFrame): ByteArray {
        val text = when (frame) {
            is HolderTurnFrame.Request -> with(frame) { "request\n$id\n$agent\n$conversation\n$epoch\n${claimant.hex}\n$text" }
            is HolderTurnFrame.Accepted -> "accepted\n${frame.id}"
            is HolderTurnFrame.Answer -> "answer\n${frame.id}\n${frame.text}"
            is HolderTurnFrame.Completed -> "completed\n${frame.id}"
            is HolderTurnFrame.Failed -> "failed\n${frame.id}\n${frame.reason}"
            is HolderTurnFrame.Refused -> "refused\n${frame.id}\n${frame.reason}"
        }
        val bytes = text.encodeToByteArray(throwOnInvalidSequence = true)
        require(decode(bytes) == frame) { "Invalid holder turn frame" }
        return bytes
    }

    fun decode(bytes: ByteArray): HolderTurnFrame? {
        if (bytes.size !in 1..MAX_FRAME_BYTES) return null
        val text = runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull() ?: return null
        val parts = text.split('\n', limit = 3)
        val requestId = parts.getOrNull(1)?.takeIf(id::matches)?.let(::RequestId) ?: return null
        val payload = parts.getOrNull(2)
        return when (parts.first()) {
            "request" -> payload?.let { request(requestId, it) }
            "accepted" -> if (payload == null) HolderTurnFrame.Accepted(requestId) else null
            "completed" -> if (payload == null) HolderTurnFrame.Completed(requestId) else null
            "answer" -> payload?.takeIf(::validText)?.let { HolderTurnFrame.Answer(requestId, it) }
            "failed" -> payload?.takeIf(::validReason)?.let { HolderTurnFrame.Failed(requestId, it) }
            "refused" -> payload?.takeIf(::validReason)?.let { HolderTurnFrame.Refused(requestId, it) }
            else -> null
        }
    }

    private fun request(requestId: RequestId, payload: String): HolderTurnFrame.Request? {
        val parts = payload.split('\n', limit = 5)
        if (parts.size != 5 || !parts[0].matches(id) || !parts[1].matches(id)) return null
        val epoch = parts[2].toULongOrNull()?.takeIf { it.toString() == parts[2] } ?: return null
        if (!parts[3].matches(nodeId) || !validText(parts[4]) || parts[4].isBlank()) return null
        return HolderTurnFrame.Request(requestId, AgentId(parts[0]), ConversationId(parts[1]), epoch, CoreNodeId(parts[3]), parts[4])
    }

    private fun validText(text: String) = '\u0000' !in text && text.encodeToByteArray().size <= MAX_TEXT_BYTES
    private fun validReason(text: String) = text.isNotBlank() && text.length <= 256 && text.none(Char::isISOControl)
}

/** Returns only a terminal failure when the answer cannot be sent in full. */
internal fun holderTurnAnswer(request: RequestId, text: String): List<HolderTurnFrame> {
    val limit = 262_144
    if (text.length > limit) {
        return listOf(HolderTurnFrame.Failed(request, "answer too large"))
    }
    val bytes = runCatching { text.encodeToByteArray(throwOnInvalidSequence = true) }.getOrNull()
    if (bytes == null || '\u0000' in text) return listOf(HolderTurnFrame.Failed(request, "invalid answer text"))
    if (bytes.size > limit) return listOf(HolderTurnFrame.Failed(request, "answer too large"))
    val chunks = mutableListOf<HolderTurnFrame>()
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 16_000, text.length)
        if (end < text.length && text[end - 1].isHighSurrogate()) end--
        chunks += HolderTurnFrame.Answer(request, text.substring(start, end))
        start = end
    }
    return chunks + HolderTurnFrame.Completed(request)
}
