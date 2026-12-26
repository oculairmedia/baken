package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.PairingError
import ca.oculair.baken.data.pairing.PairingRedeemer
import ca.oculair.baken.data.pairing.RedeemOutcome
import ca.oculair.baken.data.pairing.ScannedInvite
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerEndpoint
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.plus
import kotlinx.coroutines.supervisorScope

/**
 * Presents a scanned invite to its host over Iroh.
 *
 * The device dials with its PERSISTENT identity ([secretKeyStore] — the same
 * key the chat session uses), so the NodeId the host binds is the one that
 * reconnects afterwards. The dial address is derived from the link's hint but
 * must name the envelope's NodeId ([PairingDialAddress]); QUIC then proves the
 * host holds that key, so a tampered hint can only fail, never mis-pair.
 */
class IrohPairingRedeemer(
    private val secretKeyStore: IrohSecretKeyStore,
    private val authenticator: InviteAuthenticator = LiveInviteAuthenticator(),
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : PairingRedeemer {
    override suspend fun redeem(invite: ScannedInvite, deviceName: String): RedeemOutcome {
        val dial = PairingDialAddress.resolve(invite.nodeId, invite.dial)
            ?: return RedeemOutcome.Failed(PairingError.HOST_MISMATCH)
        val request = InviteAuthRequest(dial, invite.inviteToken, deviceName)
        return presentInvite(invite, PairedHost(invite.nodeId, dial), timeoutMs) {
            authenticator.authenticate(secretKeyStore.loadOrCreate(), request)
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L

        /** Map the host's fixed reason labels (never secret-derived) to user-facing errors. */
        fun outcomeOf(response: AppServerInboundFrame.AuthResponse, host: PairedHost): RedeemOutcome =
            inviteOutcomeOf(response, host)
    }
}

/**
 * Resolves the address to dial for an invite: the envelope's NodeId plus the
 * link's reachability hint, refusing any hint that names a different node.
 */
internal object PairingDialAddress {
    private val HOST_PORTS = Regex("^[^\\s/@,]+:\\d{1,5}(,[^\\s/@,]+:\\d{1,5})*$")

    /** Null when the hint names another host (tampered or mismatched link). */
    fun resolve(nodeId: String, hint: String?): String? {
        val dial = hint?.trim().orEmpty()
        return when {
            dial.isEmpty() -> nodeId
            HOST_PORTS.matches(dial) -> "$nodeId@$dial"
            else -> dial.takeIf { namesNode(it, nodeId) }
        }
    }

    /** `<node>@host:port` is compared textually; anything else must parse as a ticket for that node. */
    private fun namesNode(address: String, nodeId: String): Boolean {
        val named = if ('@' in address) {
            address.substringBefore('@')
        } else {
            runCatching { IrohDiagnostics.endpointIdHex(IrohAppServerTransportAdapter.parseIrohAddress(address).id()) }.getOrNull()
        }
        return named.equals(nodeId, ignoreCase = true)
    }
}

/** Real Iroh dial + auth, torn down after the single exchange. */
internal class LiveInviteAuthenticator : InviteAuthenticator {
    override suspend fun authenticate(
        secretKey: ByteArray,
        request: InviteAuthRequest,
    ): AppServerInboundFrame.AuthResponse = supervisorScope {
        // Transport readers are supervised children: the teardown ConnectionLost
        // cannot fail the exchange, and they are cancelled before returning.
        val endpoint = Endpoint.bind(EndpointOptions(relayMode = RelayMode.defaultMode(), secretKey = secretKey))
        try {
            endpoint.online()
            val transport = IrohAppServerTransportAdapter(endpoint).createTransport(
                endpoint = AppServerEndpoint(scheme = "iroh", address = request.dialAddress),
                scope = this + Dispatchers.Default,
            ) as IrohAppServerTransport
            transport.awaitConnectionReady()
            DefaultAppServerClient(transport).auth(
                AppServerCommand.Auth(
                    requestId = "pair-${UUID.randomUUID()}",
                    token = request.inviteToken,
                    capabilities = listOf(IrohFrameCodec.FRAME_PART_CAPABILITY),
                    peerName = request.peerName,
                ),
            ).also { runCatching { transport.close() } }
        } finally {
            coroutineContext.cancelChildren()
            runCatching { endpoint.close() }
        }
    }
}
