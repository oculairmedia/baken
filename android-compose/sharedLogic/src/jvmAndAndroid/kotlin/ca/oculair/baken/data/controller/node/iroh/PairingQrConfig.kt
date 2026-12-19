package ca.oculair.baken.data.controller.node.iroh

/**
 * The host's QR minting identity for `pair.invite.create`.
 * [nodeIdHex] MUST be the endpoint's real Iroh NodeId (the Ed25519 public key
 * a scanner dials and the QUIC handshake proves); [dialHint] returns the
 * current ticket / `<node>@host:port` for the scannable link (non-secret).
 */
class PairingQrConfig(
    val signer: PairQrSigner,
    val nodeIdHex: String,
    val dialHint: () -> String? = { null },
) {
    /** Embedded hosts report their active route to the local shell. */
    internal var route: (() -> String)? = null
    /** Embedded nodes serve their local shell before their peer endpoint is dialable. */
    internal var readyToInvite: () -> Boolean = { true }
}
