package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.data.controller.node.iroh.IrohNodeIdentity
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.PairedHostStore
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.composition.IrohPairingNetwork
import ca.oculair.baken.data.pairing.composition.PairingComposition
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerEndpoint
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.InviteAuthenticator
import ca.oculair.baken.data.transport.iroh.IrohAppServerTransport
import ca.oculair.baken.data.transport.iroh.IrohAppServerTransportAdapter
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import ca.oculair.baken.data.transport.iroh.release
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext

/** Local settings stand-in only. The join flow, signer checks, auth exchange and receipts are real. */
internal class ScratchPhonePairing(private val key: ByteArray, network: ScratchPhoneNetwork) : PairingPorts {
    val signer = TransportPeerId(IrohNodeIdentity.nodeIdHexFromSecretBytes(key))
    private val saved = linkedMapOf<String, PairedHost>()
    private var active: PairedHost? = null
    override val network = IrohPairingNetwork(network.directInviteAuthenticator())
    override val hostStore = object : PairedHostStore {
        override suspend fun saveAndActivate(host: PairedHost) = error("Pairing must use the fenced save")

        override suspend fun saveInactive(host: PairedHost): () -> Unit {
            saved[host.nodeId] = host
            return { active = host }
        }
    }
    override val confirmedHosts = ConfirmedHostSession()
    override val deviceName = "scratch disposable app"
    override val adminRpc = null
    override val qrEncoder = QrEncoder { error("No QR renderer in the headless verifier") }
    override fun nowMs() = System.currentTimeMillis()
    override suspend fun loadIdentityKey() = key.copyOf()

    private val flow = PairingComposition(this).joinFlow()

    suspend fun confirm(dial: ScratchDial, scopedAgent: String?): PairedHost {
        val admin = dial.pairingAdmin()
        val pending = admin.pendingInvites().single()
        val raw = dial.member.dir.resolve("pair.link").readText()
        val count = saved.size
        val submit = flow.submit(raw)
        check(submit is PairingState.ConfirmHost) { "Expected explicit confirmation: ${submit.safeLabel()}" }
        check(signer.value !in admin.pairedDevices().map { it.nodeId })
        check(confirmedHosts.observe(signer).first().size == count)
        val result = flow.confirm()
        check(result is PairingState.Paired && !result.alreadyPaired) {
            "Fresh pairing failed at ${dial.member.dir.name}: ${result.safeLabel()}"
        }
        check(submit.nodeId == result.host.nodeId && active === result.host && saved.size == count + 1)
        val receipt = checkNotNull(confirmedHosts.observe(signer).first()[TransportPeerId(result.host.nodeId)])
        check(receipt.dialAddress == result.host.dialAddress)
        val granted = admin.pairedDevices().single { it.nodeId == signer.value }
        check(granted.capabilities == setOf(IrohPeerCapabilities.ADMIN_FULL))
        check(granted.agentIds == scopedAgent?.let { setOf(it) }) { "Signed invite granted the wrong agent scope" }
        check(admin.pendingInvites().none { it.inviteId == pending.inviteId })
        flow.reset()
        return result.host
    }

    private fun PairingState.safeLabel() = if (this is PairingState.Failed) error.name else this::class.simpleName
}

/** The production authenticator's wire exchange, with only the bind/readiness adapted for the isolated LAN. */
private fun ScratchPhoneNetwork.directInviteAuthenticator() = InviteAuthenticator { secretKey, request ->
    supervisorScope {
        checkTicket(request.dialAddress)
        val endpoint = endpoint(secretKey)
        try {
            val wire = IrohAppServerTransportAdapter(endpoint).createTransport(
                AppServerEndpoint("iroh", request.dialAddress), this,
            ) as IrohAppServerTransport
            try {
                wire.awaitConnectionReady()
                DefaultAppServerClient(wire, parentScope = this).auth(AppServerCommand.Auth(
                    requestId = "pair-${UUID.randomUUID()}", token = request.inviteToken,
                    capabilities = listOf(IrohFrameCodec.FRAME_PART_CAPABILITY), peerName = request.peerName,
                ))
            } finally {
                withContext(NonCancellable) { wire.close() }
            }
        } finally {
            coroutineContext.cancelChildren()
            withContext(NonCancellable) { endpoint.release() }
        }
    }
}
