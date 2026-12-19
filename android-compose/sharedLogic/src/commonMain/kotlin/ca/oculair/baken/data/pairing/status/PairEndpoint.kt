package ca.oculair.baken.data.pairing.status

/** Public identity and current route of the host inviting a device. Never carries a ticket. */
data class PairEndpoint(val nodeId: String, val route: Route) {
    /** A pending host still serves its local shell while the peer endpoint binds. */
    enum class Route { Waiting, Direct, Relay }
}
