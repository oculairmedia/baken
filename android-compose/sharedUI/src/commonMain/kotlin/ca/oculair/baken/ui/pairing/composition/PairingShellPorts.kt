package ca.oculair.baken.ui.pairing.composition

import ca.oculair.baken.data.pairing.composition.PairingComposition
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.pairing.join.NearbyJoinAdminWire
import ca.oculair.baken.ui.pairing.AgentChoice
import ca.oculair.baken.ui.pairing.InstallAndPairBindings
import ca.oculair.baken.ui.pairing.PairingLinks
import ca.oculair.baken.ui.pairing.Nearby
import ca.oculair.baken.ui.pairing.NearbyPairing

/**
 * What the install-and-pair card needs from the platform's shell: the
 * roster, where a deep-linked pairing link waits, navigation to chat and the share action.
 * The pairing logic itself comes from [PairingPorts].
 */
interface PairingShellPorts {
    /** The agents an invite may be limited to. */
    val agents: List<AgentChoice>

    /** A deep-linked pairing link waiting to be redeemed; null when there is none. */
    val pendingLink: String?

    /** Clears [pendingLink] once the card has taken it. */
    fun consumePendingLink()

    fun openChat()

    /** Hands a pairing link to the platform's share target (share sheet, clipboard). */
    fun shareLink(link: String)
}

/** The install-and-pair card's bindings, built the same way on every client from its ports. */
fun installAndPairBindings(ports: PairingPorts, shell: PairingShellPorts): InstallAndPairBindings {
    val pairing = PairingComposition(ports)
    return InstallAndPairBindings(
        joinFlow = pairing::joinFlow,
        qrEncoder = pairing.qrEncoder,
        rpc = pairing.adminRpc,
        agents = shell.agents,
        onOpenChat = shell::openChat,
        nowMs = pairing::nowMs,
        links = PairingLinks(shell.pendingLink, shell::consumePendingLink, shell::shareLink),
        selfNodeId = pairing::selfNodeId,
        nearby = Nearby(
            hosts = ports.nearbyHostDiscovery?.let { NearbyPairing(it, ports::requesterFor) },
            joins = { NearbyJoinAdminWire.CAPABILITY in ports.hostCapabilities() },
            pickAgents = { NearbyJoinAdminWire.PICK_AGENTS_CAPABILITY in ports.hostCapabilities() },
        ),
    ).also { bindings ->
        ports.joinTransports?.let { transports -> bindings.watchJoins = { it.watchHosts(transports) } }
    }
}
