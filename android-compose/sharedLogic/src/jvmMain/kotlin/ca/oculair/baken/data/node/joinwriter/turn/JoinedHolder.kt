package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.node.joinwriter.JoinedDial
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.carrier.iroh.HolderLink
import ca.oculair.baken.data.node.carrier.iroh.dialIrohHolderLink
import ca.oculair.baken.data.node.carrier.readHolderFrame
import ca.oculair.baken.data.node.carrier.writeHolderFrame
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.carrier.iroh.dialIrohDeviceJoin
import ca.oculair.baken.data.node.carrier.iroh.withDeviceEndpoint
import ca.oculair.baken.data.node.core.device.JoiningDevice
import computer.iroh.Endpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay

internal fun interface HolderExecutor {
    suspend fun execute(request: HolderTurnFrame.Request, emit: suspend (HolderTurnFrame) -> Unit)
}

internal fun deferredHolderExecutor(current: () -> HolderExecutor?): HolderExecutor = HolderExecutor { request, emit ->
    val executor = current()
    if (executor == null) emit(HolderTurnFrame.Refused(request.id, "runtime unavailable"))
    else executor.execute(request, emit)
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

internal fun joinedIrohDial(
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
                return withDeviceEndpoint(key, ticket) { endpoint, remote ->
                    val protocols = JoinedProtocols<Endpoint, DeviceJoinChannel>(
                        join = { bound, alpn, use -> dialIrohDeviceJoin(bound, remote, alpn, use) },
                        holder = { bound -> runJoinedHolder(shell, executor, active) { dialIrohHolderLink(bound, remote, it) } },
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

internal suspend fun serveJoinedHolder(link: HolderLink, executor: HolderExecutor) {
    while (true) {
        currentCoroutineContext().ensureActive()
        link.turn { stream ->
            val request = stream.readHolderFrame() as? HolderTurnFrame.Request ?: error("expected holder request")
            check(stream.readHolderFrame() == null)
            executor.execute(request, stream::writeHolderFrame)
            stream.finish()
        }
    }
}
