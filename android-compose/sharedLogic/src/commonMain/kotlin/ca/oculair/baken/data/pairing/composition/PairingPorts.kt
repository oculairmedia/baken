package ca.oculair.baken.data.pairing.composition

import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlinx.coroutines.flow.Flow
import ca.oculair.baken.data.model.IrohServerAddress
import ca.oculair.baken.data.pairing.PairInviteSession
import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.PairedHostStore
import ca.oculair.baken.data.pairing.PairingAdminRepository
import ca.oculair.baken.data.pairing.PairingError
import ca.oculair.baken.data.pairing.PairingFlow
import ca.oculair.baken.data.pairing.PairingRedeemer
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.RedeemOutcome
import ca.oculair.baken.data.pairing.ScannedInvite
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHost
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.pairing.join.JoinListener
import ca.oculair.baken.data.pairing.join.machine.JoinApproval
import ca.oculair.baken.data.pairing.nearby.NearbyHost
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscovery
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryPort
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequester
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * How this device reaches a host to present an invite. Shared code
 * implements it per transport — `IrohPairingNetwork` on JVM and Android — so which redeemer
 * runs and how its outcomes map are never a platform decision; a platform passes only the
 * network seam the transport is built over.
 */
interface PairingNetwork {
    /** A redeemer that dials with the key [identityKey] loads: the identity the chat session uses. */
    fun redeemer(identityKey: suspend () -> ByteArray): PairingRedeemer

    /** The NodeId [secretKey] is known by on this network. */
    fun nodeIdOf(secretKey: ByteArray): String
}

/**
 * The services pairing needs that a platform physically owns. Everything
 * else — the join flow, the invite session, this device's NodeId — is built from these by
 * [PairingComposition], identically on every client.
 */
interface PairingPorts {
    /** Loads, or on first use creates, this device's PERSISTENT identity key (the one chat dials with). */
    suspend fun loadIdentityKey(): ByteArray

    /** The transport invites are presented over. */
    val network: PairingNetwork

    /** Saves a newly paired host and makes it the active backend. */
    val hostStore: PairedHostStore

    /** One in-memory session shared by this client's pairing cards and settings lifecycle. */
    val confirmedHosts: ConfirmedHostSession

    /** The name the host lists this device under. */
    val deviceName: String

    /** admin_rpc to the connected host; null when this client cannot reach one (inviting needs it). */
    val adminRpc: AdminRpcInvoker?

    /** Renders invite links as QR codes. */
    val qrEncoder: QrEncoder

    /** Wall-clock milliseconds (invite expiry, countdowns). */
    fun nowMs(): Long

    /**
     * Optional native mDNS browse seam. It remains absent until a platform wires
     * the generated Iroh binding; no fallback may fabricate discovered hosts.
     */
    val nearbyHostDiscovery: NearbyHostDiscoveryPort? get() = null

    /** What the connected host advertised (empty when none is connected): nearby joins are offered only where it says so. */
    fun hostCapabilities(): Set<String> = emptySet()

    /** Active session transports for connection-scoped join events; null retains the legacy watch. */
    val joinTransports: Flow<IChannelTransport?>? get() = null

    /** Only transports that support a direct authenticated join supply a requester. */
    fun requesterFor(host: NearbyHost): NearbyRequester? = null
}

private const val MS_PER_SEC = 1_000L

/** The pairing composition every client shares: one place builds it from [ports]. */
class PairingComposition(private val ports: PairingPorts) {
    /** The port's admin_rpc; null hides inviting. */
    val adminRpc: AdminRpcInvoker? get() = ports.adminRpc

    /** The port's QR encoder. */
    val qrEncoder: QrEncoder get() = ports.qrEncoder

    /** The port's clock. */
    fun nowMs(): Long = ports.nowMs()

    /** A fresh scan -> confirm -> pair -> persist flow over this device's identity and host store. */
    fun joinFlow(): PairingFlow = PairingFlow(
        redeemer = PairingRedeemer(::redeem),
        store = ports.hostStore,
        deviceName = ports.deviceName,
        nowMs = ports::nowMs,
    ).also { it.confirmedHosts = ports.confirmedHosts }

    /** Carry only the public id of the key the network actually used, through one save attempt. */
    private suspend fun redeem(invite: ScannedInvite, deviceName: String): RedeemOutcome {
        val network = ports.network
        val checkFailedIdentity = ports.confirmedHosts.identityObserver()
        var signer: TransportPeerId? = null
        val redeemer = network.redeemer {
            val key = ports.loadIdentityKey()
            val device = TransportPeerId(network.nodeIdOf(key))
            check(signer == null || signer == device)
            signer = device
            key
        }
        var verified = false
        try {
            val outcome = redeemer.redeem(invite, deviceName)
            if (outcome !is RedeemOutcome.Paired) return outcome
            if (!outcome.host.names(invite.nodeId)) return RedeemOutcome.Failed(PairingError.HOST_MISMATCH)
            val device = signer?.takeIf { it.value.isNotBlank() } ?: return RedeemOutcome.Failed(PairingError.SAVE_FAILED)
            // Do not mutate a redeemer's own result, which it may reuse.
            return outcome.copy().also {
                it.deviceIsCurrent = { attempt -> attempt.owns(device, readNodeId()) }
                it.receipt = ConfirmedHost(TransportPeerId(outcome.host.nodeId), outcome.host.dialAddress)
                verified = true
            }
        } finally {
            // An unsuccessful dial can still reveal that this device changed keys.
            if (!verified) signer?.let(checkFailedIdentity)
        }
    }

    private fun PairedHost.names(confirmed: String): Boolean = try {
        nodeId == confirmed && IrohServerAddress.parse(serverUrl).endpointIdHex == confirmed
    } catch (_: IllegalArgumentException) {
        false
    }

    /**
     * Bind a QR login to this device's authenticated listener. [stage] prepares the admitted backend
     * and returns a synchronous operation that must finish saving it before switching the client.
     * Starting a new login invalidates any earlier pending QR decision in this session.
     */
    suspend fun browserListener(
        listen: suspend () -> JoinListener,
        stage: suspend (PairedHost) -> (() -> Unit),
    ): JoinListener {
        val session = ports.confirmedHosts
        val login = session.newBrowserLogin()
        return ConfirmedBrowserListener(listen(), session, login, ::readNodeId, stage)
    }

    /**
     * User-triggered nearby lookup for the pairing UI. Selecting a result cannot
     * pair it; callers still use [joinFlow] with a scanned or manually pasted invite.
     */
    fun nearbyHostDiscovery(): NearbyHostDiscovery = NearbyHostDiscovery(ports.nearbyHostDiscovery)

    /** Signing a browser in from this device over [rpc]: the browser's QR is read here and approved on its host. */
    fun joinApproval(rpc: AdminRpcInvoker): JoinApproval = JoinApproval(rpc::invoke) { ports.nowMs() / MS_PER_SEC }

    /** "Pair a device": the host mints, lists and revokes invites over [rpc]. */
    fun inviteSession(rpc: AdminRpcInvoker, scope: CoroutineScope): PairInviteSession =
        PairInviteSession(PairingAdminRepository(rpc), ports.qrEncoder, scope, ports::nowMs)

    /** This device's own NodeId (groups "This device" in the paired list); null when it cannot be derived. */
    suspend fun selfNodeId(): String? {
        val checkIdentity = ports.confirmedHosts.identityObserver()
        return readNodeId().also(checkIdentity)?.value
    }

    private suspend fun readNodeId(): TransportPeerId? = try {
        withContext(Dispatchers.Default) { TransportPeerId(ports.network.nodeIdOf(ports.loadIdentityKey())) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}
