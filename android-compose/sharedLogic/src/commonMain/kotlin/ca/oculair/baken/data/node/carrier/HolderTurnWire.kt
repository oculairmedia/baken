package ca.oculair.baken.data.node.carrier

internal sealed interface HolderTurnFrame {
    val id: String

    data class Request(
        override val id: String,
        val agent: String,
        val conversation: String,
        val epoch: ULong,
        val claimant: String,
        val text: String,
    ) : HolderTurnFrame

    data class Accepted(override val id: String) : HolderTurnFrame
    data class Answer(override val id: String, val text: String) : HolderTurnFrame
    data class Completed(override val id: String) : HolderTurnFrame
    data class Failed(override val id: String, val reason: String) : HolderTurnFrame
    data class Refused(override val id: String, val reason: String) : HolderTurnFrame
}

/** LF-delimited headers in a length-bounded transport frame. Text occupies the entire tail. */
internal object HolderTurnWire {
    const val MAX_FRAME_BYTES = 65_536
    private const val MAX_TEXT_BYTES = 64_000
    private val id = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
    private val nodeId = Regex("[0-9a-f]{64}")

    fun encode(frame: HolderTurnFrame): ByteArray {
        val text = when (frame) {
            is HolderTurnFrame.Request -> with(frame) { "request\n$id\n$agent\n$conversation\n$epoch\n$claimant\n$text" }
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
        val requestId = parts.getOrNull(1)?.takeIf(id::matches) ?: return null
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

    private fun request(requestId: String, payload: String): HolderTurnFrame.Request? {
        val parts = payload.split('\n', limit = 5)
        if (parts.size != 5 || !parts[0].matches(id) || !parts[1].matches(id)) return null
        val epoch = parts[2].toULongOrNull()?.takeIf { it.toString() == parts[2] } ?: return null
        if (!parts[3].matches(nodeId) || !validText(parts[4]) || parts[4].isBlank()) return null
        return HolderTurnFrame.Request(requestId, parts[0], parts[1], epoch, parts[3], parts[4])
    }

    private fun validText(text: String) = '\u0000' !in text && text.encodeToByteArray().size <= MAX_TEXT_BYTES
    private fun validReason(text: String) = text.isNotBlank() && text.length <= 256 && text.none(Char::isISOControl)
}
