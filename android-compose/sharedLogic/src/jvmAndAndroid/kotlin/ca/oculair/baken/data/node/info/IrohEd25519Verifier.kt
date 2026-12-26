package ca.oculair.baken.data.node.info

import computer.iroh.EndpointId
import computer.iroh.IrohException
import computer.iroh.Signature

/**
 * [Ed25519Verifier] over the Iroh library every JVM and Android host already loads: an endpoint id is an Ed25519
 * public key, and iroh-base verifies with `verify_strict`, the rule the Rust core signs under.
 */
internal object IrohEd25519Verifier : Ed25519Verifier {
    override fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
        EndpointId.fromBytes(publicKey).use { key ->
            Signature.fromBytes(signature).use { sig -> key.verify(message, sig) }
        }
        true
    } catch (_: IrohException) {
        false
    }
}
