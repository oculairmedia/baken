package ca.oculair.baken.data.pairing.composition

import ca.oculair.baken.data.controller.node.iroh.IrohNodeIdentity
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.data.pairing.PairingRedeemer
import ca.oculair.baken.data.transport.iroh.InviteAuthenticator
import ca.oculair.baken.data.transport.iroh.IrohPairingRedeemer
import ca.oculair.baken.data.transport.iroh.LiveInviteAuthenticator

/**
 * Pairing over a native Iroh endpoint (JVM and Android): invites are
 * presented by [IrohPairingRedeemer] through [authenticator], the network seam.
 */
class IrohPairingNetwork(
    private val authenticator: InviteAuthenticator = LiveInviteAuthenticator(),
) : PairingNetwork {
    override fun redeemer(identityKey: suspend () -> ByteArray): PairingRedeemer =
        IrohPairingRedeemer(IrohSecretKeyStore { identityKey() }, authenticator)

    override fun nodeIdOf(secretKey: ByteArray): String = IrohNodeIdentity.nodeIdHexFromSecretBytes(secretKey)
}
