package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.node.carrier.device.DeviceCarrier
import ca.oculair.baken.data.node.carrier.device.DeviceDial
import ca.oculair.baken.data.node.carrier.device.DeviceProtocol
import ca.oculair.baken.data.node.carrier.device.DeviceProtocols
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.carrier.device.HolderLink
import ca.oculair.baken.data.node.carrier.readHolderFrame
import ca.oculair.baken.data.node.carrier.writeHolderFrame
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal fun interface JoinedDial {
    suspend fun connect(protocol: String, exchange: suspend (DeviceJoinChannel) -> String): String

    suspend fun connectWithHolder(
        protocol: String, exchange: suspend (DeviceJoinChannel, (suspend () -> Unit)?) -> String,
    ): String = connect(protocol) { exchange(it, null) }
}

internal fun interface HolderExecutor {
    suspend fun execute(request: HolderTurnFrame.Request, emit: suspend (HolderTurnFrame) -> Unit)
}

internal fun deferredHolderExecutor(current: () -> HolderExecutor?): HolderExecutor = object : HolderExecutor {
    override suspend fun execute(request: HolderTurnFrame.Request, emit: suspend (HolderTurnFrame) -> Unit) {
        val executor = current()
        if (executor == null) emit(HolderTurnFrame.Refused(request.id, "runtime unavailable"))
        else executor.execute(request, emit)
    }


}

internal class JoinedProtocols<E, C>(
    private val join: suspend (E, String, suspend (C) -> String) -> String,
    private val holder: suspend (E) -> Unit,
) {
    suspend fun connect(
        protocol: String, bind: suspend (suspend (E) -> String) -> String,
        exchange: suspend (C, suspend () -> Unit) -> String,
    ): String = bind { endpoint -> join(endpoint, protocol) { exchange(it) { holder(endpoint) } } }
}

internal fun joinedDeviceDial(
    carrier: DeviceCarrier<*>,
    device: JoiningDevice, ticket: String, shell: String, executor: HolderExecutor, active: () -> Boolean,
): JoinedDial =
    object : JoinedDial {
        override suspend fun connect(protocol: String, exchange: suspend (DeviceJoinChannel) -> String): String =
            connectWithHolder(protocol) { wire, _ -> exchange(wire) }

        override suspend fun connectWithHolder(
            protocol: String, exchange: suspend (DeviceJoinChannel, (suspend () -> Unit)?) -> String,
        ): String {
            val key = device.shellKey()
            try {
                return carrier.dial(DeviceDial(key, ticket)) { endpoint ->
                    val protocols = JoinedProtocols<DeviceProtocols, DeviceJoinChannel>(
                        join = { bound, alpn, use -> bound.join(DeviceProtocol(alpn), use) },
                        holder = { bound -> runJoinedHolder(shell, executor, active) { bound.holder(it) } },
                    )
                    protocols.connect(protocol, { use -> use(endpoint) }, exchange)
                }
            } finally {
                key.fill(0)
            }
        }
    }

internal suspend fun runJoinedHolder(
    shell: String, executor: HolderExecutor, active: () -> Boolean,
    dial: suspend (suspend (HolderLink) -> Unit) -> Unit,
) {
    var backoff = 250L
    while (active()) {
        currentCoroutineContext().ensureActive()
        try {
            dial { link -> if (link.peer == shell && active()) serveJoinedHolder(link, executor) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The resume session remains authoritative for membership and liveness.
        }
        if (!active()) return
        delay(backoff)
        backoff = (backoff * 2).coerceAtMost(8_000L)
    }
}

internal suspend fun serveJoinedHolder(link: HolderLink, executor: HolderExecutor): Unit = coroutineScope {
    while (true) {
        currentCoroutineContext().ensureActive()
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        launch {
            try {
                link.turn { stream ->
                    val request = stream.readHolderFrame() as? HolderTurnFrame.Request ?: error("expected holder request")
                    check(stream.readHolderFrame() == null)
                    ready.complete(Unit)
                    if (request.clientMessageId == null) {
                        executor.execute(request, stream::writeHolderFrame)
                        stream.finish()
                    } else {
                        executor.acknowledgeChat(request, stream)
                    }
                }
            } finally {
                ready.complete(Unit)
            }
        }
        ready.await()
    }
}

private suspend fun HolderExecutor.acknowledgeChat(request: HolderTurnFrame.Request, stream: DeviceJoinChannel) {
    var sent = false
    execute(request) { frame ->
        if (!sent) {
            sent = true
            val reply = if (frame is HolderTurnFrame.Failed) HolderTurnFrame.Refused(frame.id, frame.reason) else frame
            stream.writeHolderFrame(reply)
            stream.finish()
        }
    }
}
