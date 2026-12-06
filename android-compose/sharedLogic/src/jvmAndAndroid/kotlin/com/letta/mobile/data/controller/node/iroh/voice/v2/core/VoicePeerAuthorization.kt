package com.letta.mobile.data.controller.node.iroh.voice.v2.core

import com.letta.mobile.data.transport.identity.TransportPeerId
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.adminError
import com.letta.mobile.data.controller.node.iroh.stream.AdminRpcStreamedCall

internal fun AdminRpcRequestContext?.voicePeer(capability: String = IrohPeerCapabilities.CHAT_SEND): String =
    this?.takeIf { it.authenticated }
        ?.let { voicePeerId(it.authenticatedEndpointId?.let(::TransportPeerId), it.pairedDevice, it.grantedCapabilities, capability) }
        ?: adminError("forbidden")

// The streaming transport only supplies an endpoint ID for an authenticated session.
internal fun AdminRpcStreamedCall.voicePeerOrNull(capability: String = IrohPeerCapabilities.CHAT_SEND): String? =
    voicePeerId(authenticatedEndpointId?.let(::TransportPeerId), pairedDevice, grantedCapabilities, capability)

private fun voicePeerId(endpointId: TransportPeerId?, paired: Boolean, grants: Set<String>, capability: String): String? =
    endpointId?.value?.takeIf {
        it.isNotBlank() && (paired || IrohPeerCapabilities.ADMIN_FULL in grants) &&
            IrohPeerCapabilities.isAllowed(grants, capability)
    }
