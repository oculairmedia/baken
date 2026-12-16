package com.letta.mobile.data.node

import com.letta.mobile.data.node.attach.NodeSessionDialer
import com.letta.mobile.data.node.carrier.NodeAddress
import com.letta.mobile.data.node.carrier.NodeCarrierException
import com.letta.mobile.data.node.carrier.NodeCarrierFailure
import com.letta.mobile.data.node.carrier.iroh.IrohNodeCarrier
import com.letta.mobile.data.transport.iroh.DEFAULT_READY_TIMEOUT
import com.letta.mobile.data.transport.iroh.DirectAppServerDial
import com.letta.mobile.data.transport.iroh.IrohAuthFailure
import com.letta.mobile.data.transport.iroh.IrohConnectConfig
import com.letta.mobile.data.transport.iroh.RemoteNodeSessionOpener
import computer.iroh.Endpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Shared remote session binding for Android and desktop. Each call opens an independent authenticated link. */
val remoteNodeSessions: RemoteNodeSessionOpener = RemoteNodeSessionOpener(::openRemoteNodeSession)

/**
 * Attach the shell to [ticket] on the endpoint already bound to its identity.
 * The timeout covers the opening streams and auth response as well as the initial dial.
 */
suspend fun openRemoteNodeSession(
    endpoint: Endpoint,
    ticket: String,
    config: IrohConnectConfig,
    scope: CoroutineScope,
): DirectAppServerDial {
    val dialer = NodeSessionDialer(IrohNodeCarrier(endpoint, scope), NodeAddress(ticket), scope)
    var pending: DirectAppServerDial? = null
    try {
        val result = withTimeoutOrNull(DEFAULT_READY_TIMEOUT) {
            dialer.dial(config).also { pending = it }
        } ?: error("Node session handshake timed out")
        pending = null
        return result
    } catch (failure: NodeCarrierException) {
        val denied = when (val detail = failure.failure) {
            is NodeCarrierFailure.AuthRejected -> true
            is NodeCarrierFailure.Closed -> detail.closure.authenticationDenied
            else -> false
        }
        if (denied) {
            throw IrohAuthFailure("Node authentication refused", failure)
        }
        throw failure
    } finally {
        // A timeout may win between a successful open and resumption of its caller.
        pending?.let { withContext(NonCancellable) { it.close("opening_cancelled") } }
    }
}
