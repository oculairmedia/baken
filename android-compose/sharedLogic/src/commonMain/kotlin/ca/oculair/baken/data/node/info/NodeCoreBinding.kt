package ca.oculair.baken.data.node.info

import ca.oculair.baken.data.hash.Sha256
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder

/**
 * node.info's `core_binding` (info-v1 "Core binding"): the node's Rust core id and the core's Ed25519
 * signature binding it to the endpoint that answered. As read it proves nothing; [NodeCoreBindingVerifier]
 * decides.
 *
 * @property coreNodeId the core's node id (its public key), lowercase hex.
 * @property signature the 64-byte signature, lowercase hex.
 */
@Serializable
data class NodeCoreBinding(
    @SerialName("core_node_id") val coreNodeId: String,
    val signature: String,
) {
    /**
     * The 32-byte message a core signs to bind [coreNodeId] to the shell endpoint [endpoint]: SHA-256 of the domain,
     * one zero byte and the two ids' bytes. Null when either is not a canonical id.
     */
    fun message(endpoint: TransportPeerId): ByteArray? {
        val coreBytes = canonicalHex(coreNodeId, ID_BYTES) ?: return null
        val endpointBytes = canonicalHex(endpoint.value, ID_BYTES) ?: return null
        return Sha256.digest(DOMAIN.encodeToByteArray() + byteArrayOf(0) + coreBytes + endpointBytes)
    }

    companion object {
        /** The domain of the signed message; the Rust core's `CORE_BINDING_DOMAIN`. */
        const val DOMAIN: String = "baken 2026-12-18 node.info core binding v1"

        private const val ID_BYTES = 32
        private const val SIGNATURE_BYTES = 64

        /** [text]'s bytes when it is exactly [size] bytes of lowercase hex, else null. */
        internal fun canonicalHex(text: String, size: Int): ByteArray? {
            if (text.length != size * 2) return null
            if (!text.all(::isLowerHexDigit)) return null
            return ByteArray(size) { index -> text.substring(index * 2, index * 2 + 2).toInt(HEX_RADIX).toByte() }
        }

        internal fun signatureBytes(text: String): ByteArray? = canonicalHex(text, SIGNATURE_BYTES)

        private const val HEX_RADIX = 16

        private fun isLowerHexDigit(char: Char): Boolean = char in '0'..'9' || char in 'a'..'f'
    }
}

/** Strict Ed25519 (RFC 8032) verification: a platform port, since common code has no Ed25519. */
internal fun interface Ed25519Verifier {
    /** Whether [signature] over [message] verifies strictly under the 32-byte [publicKey]. Never throws. */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean
}

/**
 * Turns a node.info answer into the core id it proves for one session. The session's endpoint id must come from the
 * client's own transport (the endpoint it dialled and the handshake authenticated), never from a response.
 */
internal class NodeCoreBindingVerifier(private val ed25519: Ed25519Verifier) {
    /**
     * The core node id (lowercase hex, as a `CoreNodeId` and a refusal's `holder_node_id` spell it) that [info]'s
     * binding proves for the session whose carrier-authenticated endpoint is [session], or null: an old node without
     * the field, a session without an endpoint identity, a malformed field, or a signature that does not verify for
     * exactly this core and this endpoint.
     */
    fun verifiedCoreNodeId(session: TransportPeerId?, info: NodeInfo): String? {
        val binding = info.coreBinding ?: return null
        val endpoint = session ?: return null
        return binding.coreNodeId.takeIf { verifies(binding, endpoint) }
    }

    private fun verifies(binding: NodeCoreBinding, endpoint: TransportPeerId): Boolean {
        val message = binding.message(endpoint) ?: return false
        val signature = NodeCoreBinding.signatureBytes(binding.signature) ?: return false
        val core = NodeCoreBinding.canonicalHex(binding.coreNodeId, CORE_ID_BYTES) ?: return false
        return runCatching { ed25519.verify(core, message, signature) }.getOrDefault(false)
    }

    private companion object {
        const val CORE_ID_BYTES = 32
    }
}

/**
 * Decodes node.info's optional `core_binding` without ever failing the answer: a value of the wrong shape (not an
 * object, a missing or non-string field) reads null, as an absent one does, so the rest of node.info still decodes.
 * Only the field's shape is checked here; [NodeCoreBindingVerifier] judges the content.
 */
internal object TolerantCoreBindingSerializer : KSerializer<NodeCoreBinding?> {
    private val strict = NodeCoreBinding.serializer()

    @OptIn(ExperimentalSerializationApi::class)
    override val descriptor: SerialDescriptor = strict.descriptor.nullable

    override fun serialize(encoder: Encoder, value: NodeCoreBinding?) {
        encoder.encodeNullableSerializableValue(strict, value)
    }

    override fun deserialize(decoder: Decoder): NodeCoreBinding? {
        val json = decoder as? JsonDecoder ?: return decoder.decodeNullableSerializableValue(strict)
        val element = json.decodeJsonElement()
        return try {
            json.json.decodeFromJsonElement(strict, element)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
