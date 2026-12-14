package com.letta.mobile.data.pairing.join

/** Authenticated admin RPC surface for reviewing requester-initiated nearby joins. */
object NearbyJoinAdminWire {
    const val REQUESTS = "pair.join.requests"
    const val CLAIM = "pair.join.claim"

    val METHODS: Set<String> = setOf(REQUESTS, CLAIM)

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
