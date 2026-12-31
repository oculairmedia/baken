package ca.oculair.baken.data.pairing.join

/** Authenticated admin RPC surface for reviewing requester-initiated nearby joins. */
object NearbyJoinAdminWire {
    /** Payload-free invalidation; only authenticated approvers receive it. */
    const val PUSH_FRAME = "join_requests_updated"

    /** The host sends [PUSH_FRAME] whenever it queues a new request. */
    const val PUSH_CAPABILITY = "pair.join.push.v1"

    const val REQUESTS = "pair.join.requests"
    const val CLAIM = "pair.join.claim"

    val METHODS: Set<String> = setOf(REQUESTS, CLAIM)

    /**
     * Advertised in the host's capabilities only while it takes nearby joins (requests from devices on the same local
     * network). A client looks for join requests only on a host that advertises it.
     */
    const val CAPABILITY = "pair.join.nearby.v1"

    /**
     * Advertised by a host that applies an approver's picked agents inside the admitting confirmation and echoes them.
     * An approver offers Pick agents only to such a host, so a device is never admitted wider than was chosen.
     */
    const val PICK_AGENTS_CAPABILITY = "pair.join.pick_agents.v1"

    const val REQUESTS_KEY = "requests"
    const val REQUEST_ID = "requestId"
    const val REQUESTER_NODE_ID = "requesterNodeId"
    const val NAME = "name"
    const val CREATED_AT_SEC = "createdAtSec"
    const val EXPIRES_AT_SEC = "expiresAtSec"

    /** On a claim: seconds the host still waits for the decision, by its own clock (no cross-device comparison). */
    const val EXPIRES_IN_SEC = "expiresInSec"
    const val REQUESTED_ACCESS = "requestedAccess"
    const val CLAIMED = "claimed"
    const val HOST_NODE_ID = "hostNodeId"
    const val HOST_NONCE = "hostNonce"
    const val REQUESTER_NONCE = "requesterNonce"
}
