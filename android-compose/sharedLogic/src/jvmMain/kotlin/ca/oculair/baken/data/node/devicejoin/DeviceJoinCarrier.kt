package ca.oculair.baken.data.node.devicejoin

import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.carrier.DeviceJoinWireFailure
import ca.oculair.baken.data.node.core.device.DeviceJoinDesktop
import ca.oculair.baken.data.node.core.device.DeviceJoinHost
import ca.oculair.baken.data.node.core.device.JoinDenied
import ca.oculair.baken.data.node.info.NodeCoreBinding
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal const val DEVICE_JOIN = "baken/device-join/1"
internal const val DEVICE_RESUME = "baken/device-resume/1"
internal const val DEVICE_DISCONNECTED = "DISCONNECTED_AFTER_ACTIVE"

/** Dispatch one accepted connection. The dispatch owner keeps the offer open for other peers. */
internal suspend fun serveDeviceJoin(
    wire: DeviceJoinChannel,
    shell: String,
    generation: Long?,
    rights: Set<String>,
    membership: DeviceJoinHost,
    onActive: () -> Unit = {},
    onClose: () -> Unit = {},
): String {
    val ownership = membership.joinSessions?.session(wire, onActive, onClose)
    if (wire.peer == shell && wire.protocol in servedProtocols) ownership?.claim()
    return runDeviceJoin(wire, shell, JoinLifecycle(
        ownership?.let { it::activate } ?: onActive,
        ownership?.let { it::release } ?: onClose,
        wire::finish,
    )) {
        wire.serveJoinExchange(generation, rights, membership)
    }
}

private fun requireOffer(generation: Long?): Long = generation ?: throw JoinDenied("EXPIRED")

private val servedProtocols = setOf(DEVICE_JOIN, DEVICE_RESUME)

private suspend fun DeviceJoinChannel.serveJoinExchange(
    generation: Long?,
    rights: Set<String>,
    membership: DeviceJoinHost,
) {
    val session = peer
    val (epoch, proof) = when (protocol) {
        DEVICE_JOIN -> {
            val offer = requireOffer(generation)
            offer to redeem(offer, membership)
        }
        DEVICE_RESUME -> membership.resumeGeneration(session) to decodeBinding(required())
        else -> throw JoinDenied("UNSUPPORTED")
    }
    currentCoroutineContext().ensureActive()
    membership.pin(epoch, session, proof, rights)
    membership.ensureAdd(epoch)
    val bootstrap = membership.commit(epoch)
    validateBootstrap(bootstrap)
    writeFrame("committed", CONTROL_BYTES)
    writeFrame(bootstrap, BOOTSTRAP_BYTES)
    if (required() != "received") throw JoinDenied("UNSUPPORTED")
    currentCoroutineContext().ensureActive()
    membership.received(epoch, session, rights)
}

private suspend fun DeviceJoinChannel.redeem(
    generation: Long,
    host: DeviceJoinHost,
): NodeCoreBinding {
    val secret = host.secret(generation, peer)
    var consumed = false
    try {
        writeFrame(secret, CONTROL_BYTES)
        val fields = required().split(' ')
        if (fields.size != 3 || fields[0].isEmpty()) throw JoinDenied("UNSUPPORTED")
        val proof = checkedBinding(NodeCoreBinding(fields[1], fields[2]))
        currentCoroutineContext().ensureActive()
        host.redeem(generation, peer, fields[0])
        consumed = true
        return proof
    } finally {
        if (!consumed) host.invalidateOffer(generation, peer)
    }
}

internal suspend fun connectDeviceJoin(
    wire: DeviceJoinChannel,
    shell: String,
    desktop: DeviceJoinDesktop,
    onActive: () -> Unit,
    onClose: () -> Unit,
    prepare: suspend () -> Unit = {},
    beforeRedeem: () -> Unit = {},
): String = runDeviceJoin(wire, shell, JoinLifecycle(onActive, onClose, prepare = prepare)) {
    val proof = checkedBinding(desktop.binding(wire.peer))
    when (wire.protocol) {
        DEVICE_RESUME -> wire.writeFrame(Json.encodeToString(NodeCoreBinding.serializer(), proof), CONTROL_BYTES)
        DEVICE_JOIN -> {
            val secret = wire.required()
            if (secret.any(Char::isWhitespace)) throw JoinDenied("UNSUPPORTED")
            currentCoroutineContext().ensureActive()
            beforeRedeem()
            wire.writeFrame("$secret ${proof.coreNodeId} ${proof.signature}", CONTROL_BYTES)
        }
        else -> throw JoinDenied("UNSUPPORTED")
    }
    if (wire.required() != "committed") throw JoinDenied("UNSUPPORTED")
    val bootstrap = wire.required(BOOTSTRAP_BYTES)
    validateBootstrap(bootstrap)
    currentCoroutineContext().ensureActive()
    desktop.accept(wire.peer, bootstrap)
    currentCoroutineContext().ensureActive()
    wire.writeFrame("received", CONTROL_BYTES)
    wire.finish()
    // Host finishes its send half only after receiving and rechecking our acknowledgement.
    if (wire.readFrame(CONTROL_BYTES) != null) throw JoinDenied("UNSUPPORTED")
}

internal suspend fun retryPendingDeviceResume(
    clock: TimeSource = TimeSource.Monotonic,
    jitter: (Long) -> Long = { Random.nextLong(1, it + 1) },
    attempt: suspend (() -> Unit) -> String,
): String {
    var ceiling = 1_000L
    while (true) {
        var activeAt: kotlin.time.TimeMark? = null
        val result = attempt { activeAt = clock.markNow() }
        if (result != "PENDING" && result != DEVICE_DISCONNECTED) return result
        if (result == DEVICE_DISCONNECTED && (activeAt?.elapsedNow() ?: 0.seconds) >= 30.seconds) {
            ceiling = 1_000L
        }
        delay(jitter(ceiling).coerceIn(1L, ceiling))
        ceiling = minOf(30_000L, ceiling * 2)
    }
}

private suspend fun DeviceJoinChannel.required(limit: Int = CONTROL_BYTES): String = try {
    readFrame(limit) ?: throw JoinDenied("PENDING")
} catch (failure: DeviceJoinWireFailure) {
    if (limit == BOOTSTRAP_BYTES && failure.oversized) throw JoinDenied("INVALID_CHAIN")
    throw failure
}

private fun checkedBinding(binding: NodeCoreBinding): NodeCoreBinding {
    if (!isJoinHex(binding.coreNodeId, 64) || !isJoinHex(binding.signature, 128)) throw JoinDenied("INVALID_PROOF")
    return binding
}

private fun decodeBinding(text: String): NodeCoreBinding = try {
    checkedBinding(Json.decodeFromString(NodeCoreBinding.serializer(), text))
} catch (_: SerializationException) {
    throw JoinDenied("UNSUPPORTED")
}
