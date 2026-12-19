package ca.oculair.baken.data.pairing.join

/** Authenticated admin RPC surface for reviewing requester-initiated nearby joins. */
object NearbyJoinAdminWire {
    const val REQUESTS = "pair.join.requests"
    const val CLAIM = "pair.join.claim"

    val METHODS: Set<String> = setOf(REQUESTS, CLAIM)

    /**
     * Advertised in the host's capabilities only while it takes nearby joins (requests from devices on the same local
     * network). A host advertising it applies an approver's chosen access and picked agents in the one confirmation
     * that admits the device, so nothing has to narrow a device after the fact. A client looks for join requests, and
     * offers picked agents, only on a host that advertises it.
     */
    const val CAPABILITY = "pair.join.nearby.v1"

    const val REQUESTS_KEY = "requests"
    const val REQUEST_ID = "requestId"
    const val REQUESTER_NODE_ID = "requesterNodeId"
    const val NAME = "name"
    const val CREATED_AT_SEC = "createdAtSec"
    const val EXPIRES_AT_SEC = "expiresAtSec"
    const val REQUESTED_ACCESS = "requestedAccess"
    const val CLAIMED = "claimed"
    const val HOST_NODE_ID = "hostNodeId"
    const val HOST_NONCE = "hostNonce"
    const val REQUESTER_NONCE = "requesterNonce"
}
