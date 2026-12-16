package com.letta.mobile.data.transport.iroh

import com.letta.mobile.data.model.IrohServerAddress
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.util.runCatchingCancellable
import computer.iroh.Endpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The primary owns this endpoint even on a dial that did not start the notebook service. */
internal suspend fun <T : Any> IrohChannelTransport.borrowPairedEndpoint(
    states: StateFlow<IrohConnectionState>,
    primary: String,
    agent: String,
    block: suspend (Endpoint, () -> Boolean, JsonObject, suspend () -> Boolean) -> T?,
): T? {
    val handle = (states.value as? IrohConnectionState.Ready)?.handle ?: return null
    val (endpoint, identity) = handle.pairedEndpoint ?: return null
    return whilePaired(states, handle, primary, identity, agent) { valid, result, reaffirm ->
        block(endpoint, valid, result, reaffirm)
    }
}

/** A new authentication, even with the same host and label, invalidates this borrow. */
internal suspend fun <T : Any> IrohChannelTransport.whilePaired(
    states: StateFlow<IrohConnectionState>,
    handle: IrohConnectionHandle,
    primary: String,
    identity: StateFlow<(() -> String?)?>,
    agent: String,
    block: suspend (() -> Boolean, JsonObject, suspend () -> Boolean) -> T?,
): T? {
    val borrow = PairedBorrow(this, states, handle, primary, identity)
    if (!borrow.isCurrent() || !handle.matchesPrimary(primary)) return null
    return try {
        coroutineScope {
            val lease = coroutineContext.job
            val closed = transportJob.invokeOnCompletion { lease.cancel() }
            val replaced = launch(start = CoroutineStart.UNDISPATCHED) {
                states.first { (it as? IrohConnectionState.Ready)?.handle !== handle }
                lease.cancel()
            }
            val revoked = launch(start = CoroutineStart.UNDISPATCHED) {
                identity.first { it?.invoke() != primary }
                lease.cancel()
            }
            try {
                lease.ensureActive()
                fun valid() = lease.isActive && borrow.isCurrent()
                if (!valid()) return@coroutineScope null
                val result = pairedPlacement(agent, handle::adminRpc) ?: return@coroutineScope null
                suspend fun reaffirm(): Boolean =
                    valid() && pairedPlacement(agent, handle::adminRpc) == result && valid()
                if (valid()) block(::valid, result, ::reaffirm).takeIf { borrow.isCurrent() } else null
            } finally {
                closed.dispose()
                replaced.cancel()
                revoked.cancel()
            }
        }
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (borrow.isCurrent()) throw cancelled
        null
    }
}

/**
 * Whether a borrow of [handle]'s paired endpoint still holds: the transport is open, [primary] is still the paired
 * identity, and [handle] is still the ready dial of the connection generation the borrow started on.
 */
private class PairedBorrow(
    private val transport: IrohChannelTransport,
    private val states: StateFlow<IrohConnectionState>,
    private val handle: IrohConnectionHandle,
    private val primary: String,
    private val identity: StateFlow<(() -> String?)?>,
) {
    private val generation = transport.frameCollectorConnectionGeneration

    fun isCurrent(): Boolean = transport.transportJob.isActive && identity.value?.invoke() == primary &&
        sameConnection() && handle.isConnectionAlive

    private fun sameConnection(): Boolean = (states.value as? IrohConnectionState.Ready)?.handle === handle &&
        transport.frameCollectorConnectionGeneration == generation && transport.hostNodeId == primary
}

private fun IrohConnectionHandle.matchesPrimary(primary: String): Boolean = try {
    config.token.isBlank() && IrohChannelTransport.isIrohUrl(config.baseShimUrl) &&
        IrohServerAddress.parse(config.baseShimUrl).endpointIdHex == primary &&
        IrohServerAddress.parse(ticket).endpointIdHex == primary
} catch (_: IllegalArgumentException) {
    false
}

/**
 * A successful placement read on this exact dial requires a current unrestricted admin pairing.
 * A token-free handshake alone may also admit a static allowlist. The auth response's paired flag
 * only describes invite redemption.
 */
internal suspend fun pairedPlacement(
    agent: String,
    call: suspend (String, String, String?) -> AppServerInboundFrame.AdminRpcResponse,
): JsonObject? = pairedRead {
    call("node.placement.get", "", buildJsonObject { put("agent_id", agent) }.toString())
}

internal suspend fun pairedRead(request: suspend () -> AppServerInboundFrame.AdminRpcResponse): JsonObject? =
    runCatchingCancellable {
        val reply = request()
        (reply.result as? JsonObject)?.takeIf { reply.success && reply.error == null && reply.requestId.isNotBlank() }
    }.getOrElse { failure ->
        if (failure !is Exception) throw failure
        null
    }
