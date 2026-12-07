package com.letta.mobile.data.notify

import com.letta.mobile.data.node.carrier.NodePeerIdentity

/** Namespaces a notification key only when the producer can prove which host sent it. */
fun notificationKeyOnHost(key: String, hostId: NodePeerIdentity?): String =
    if (hostId == null) key else "host:${hostId.value.length}:${hostId.value}:$key"
