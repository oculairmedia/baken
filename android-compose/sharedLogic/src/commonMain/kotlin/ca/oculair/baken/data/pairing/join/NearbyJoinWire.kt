package ca.oculair.baken.data.pairing.join

import ca.oculair.baken.data.serialization.LettaJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.KSerializer

/**
 * Typed, bounded wire representation for the proposed requester-initiated nearby join protocol.
 * This codec only parses and emits request/acknowledgement payloads; it neither opens a listener nor authorizes a join.
 */
internal object NearbyJoinWire {
    const val PROTOCOL = "meridian/join-request/1"
    const val MAX_REQUEST_BYTES = 1_024
    const val MAX_ACK_BYTES = 256
    const val MAX_REQUEST_ID_CHARS = 128

    internal data class Request(
        val requestId: String,
        val requester: JoinNodeId,
        val displayName: String,
        val host: JoinNodeId,
        val nonce: JoinNonce,
        val createdAtSec: Long,
        val expiresAtSec: Long,
        val requestedAccess: JoinAccess,
    ) {
        override fun toString(): String =
            "Request(requestId=$requestId, requester=$requester, displayName=$displayName, host=$host, nonce=<redacted>, " +
                "createdAtSec=$createdAtSec, expiresAtSec=$expiresAtSec, requestedAccess=${requestedAccess.wire})"
    }

    internal data class Acknowledgement(val requestId: String)

    fun encodeRequest(request: Request): String? {
        if (!request.isValid()) return null
        return LettaJson.wire.encodeToString(RequestDto.serializer(), request.toDto()).takeIf(::fitsRequest)
    }

    fun decodeRequest(text: String): Request? {
        if (!fitsRequest(text)) return null
        val dto = decodeExact(RequestDto.serializer(), text) ?: return null
        return dto.toRequest()?.takeIf { it.isValid() }
    }

    fun encodeAcknowledgement(acknowledgement: Acknowledgement): String? {
        if (!acknowledgement.requestId.isValidRequestId()) return null
        return LettaJson.wire.encodeToString(AcknowledgementDto.serializer(), acknowledgement.toDto()).takeIf(::fitsAck)
    }

    fun decodeAcknowledgement(text: String): Acknowledgement? {
        if (!fitsAck(text)) return null
        val dto = decodeExact(AcknowledgementDto.serializer(), text) ?: return null
        return dto.toAcknowledgement()?.takeIf { it.requestId.isValidRequestId() }
    }

    private fun Request.isValid(): Boolean =
        requestId.isValidRequestId() &&
            displayName.encodeToByteArray().size <= JoinRequestCodec.MAX_NAME_BYTES &&
            displayName == JoinDisplayName.clean(displayName) &&
            createdAtSec >= 0 && expiresAtSec > createdAtSec &&
            expiresAtSec - createdAtSec <= JoinPolicy.PENDING_TTL_SEC

    private fun String.isValidRequestId(): Boolean = isNotBlank() && length <= MAX_REQUEST_ID_CHARS

    private fun fitsRequest(text: String): Boolean = text.encodeToByteArray().size <= MAX_REQUEST_BYTES

    private fun fitsAck(text: String): Boolean = text.encodeToByteArray().size <= MAX_ACK_BYTES

    @Serializable
    private data class RequestDto(
        @SerialName("requestId") val requestId: String,
        @SerialName("requester") val requester: PeerDto,
        @SerialName("host") val host: HostDto,
        @SerialName("nonce") val nonce: String,
        @SerialName("createdAtSec") val createdAtSec: Long,
        @SerialName("expiresAtSec") val expiresAtSec: Long,
        @SerialName("requestedAccess") val requestedAccess: String,
    ) {
        fun toRequest(): Request? {
            val requesterId = JoinNodeId.parse(requester.nodeId) ?: return null
            val hostId = JoinNodeId.parse(host.nodeId) ?: return null
            val parsedNonce = JoinNonce.parse(nonce) ?: return null
            return JoinAccess.of(requestedAccess)?.let { access ->
                Request(requestId, requesterId, requester.displayName, hostId, parsedNonce, createdAtSec, expiresAtSec, access)
            }
        }
    }

    @Serializable
    private data class PeerDto(
        @SerialName("nodeId") val nodeId: String,
        @SerialName("displayName") val displayName: String,
    )

    @Serializable
    private data class HostDto(@SerialName("nodeId") val nodeId: String)

    @Serializable
    private data class AcknowledgementDto(
        @SerialName("accepted") val accepted: Boolean,
        @SerialName("requestId") val requestId: String,
    ) {
        fun toAcknowledgement(): Acknowledgement? = requestId.takeIf { accepted }?.let(::Acknowledgement)
    }

    private fun Request.toDto(): RequestDto = RequestDto(
        requestId = requestId,
        requester = PeerDto(requester.hex, displayName),
        host = HostDto(host.hex),
        nonce = nonce.text,
        createdAtSec = createdAtSec,
        expiresAtSec = expiresAtSec,
        requestedAccess = requestedAccess.wire,
    )

    private fun Acknowledgement.toDto(): AcknowledgementDto = AcknowledgementDto(true, requestId)
}

// The shared wire codec tolerates additions. This handshake has an exact, versioned shape.
private fun <T> decodeExact(serializer: KSerializer<T>, text: String): T? = runCatching {
    val element = LettaJson.wire.parseToJsonElement(text)
    val dto = LettaJson.wire.decodeFromJsonElement(serializer, element)
    dto.takeIf { LettaJson.wire.encodeToJsonElement(serializer, it) == element }
}.getOrNull()
