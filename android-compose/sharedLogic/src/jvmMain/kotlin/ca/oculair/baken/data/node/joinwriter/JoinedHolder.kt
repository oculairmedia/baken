package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.carrier.iroh.HolderLink
import ca.oculair.baken.data.node.carrier.iroh.dialIrohHolderLink
import ca.oculair.baken.data.node.carrier.readHolderFrame
import ca.oculair.baken.data.node.carrier.writeHolderFrame
import ca.oculair.baken.data.node.core.device.JoiningDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun interface HolderExecutor {
    suspend fun execute(request: HolderTurnFrame.Request, emit: suspend (HolderTurnFrame) -> Unit)
}

internal fun deferredHolderExecutor(current: () -> HolderExecutor?): HolderExecutor = HolderExecutor { request, emit ->
    val executor = current()
    if (executor == null) emit(HolderTurnFrame.Refused(request.id, "runtime unavailable"))
    else executor.execute(request, emit)
}

internal suspend fun runJoinedHolder(device: JoiningDevice, ticket: String, shell: String, executor: HolderExecutor) {
    try {
        val key = device.shellKey()
        try {
            dialIrohHolderLink(key, ticket) { link ->
                if (link.peer == shell) serveJoinedHolder(link, executor)
            }
        } finally {
            key.fill(0)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A failed auxiliary channel must not terminate the joined session.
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
