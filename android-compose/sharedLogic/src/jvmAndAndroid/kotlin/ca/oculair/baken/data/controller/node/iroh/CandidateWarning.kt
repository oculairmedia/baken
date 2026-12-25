package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import computer.iroh.Endpoint
import kotlinx.coroutines.CancellationException

private const val CANDIDATE_LIMIT = 32

internal class CandidateWarning {
    private var previous = emptySet<String>()

    @Synchronized
    fun observe(addresses: List<String>): Boolean {
        val current = addresses.toSet()
        val warn = current != previous && current.size > CANDIDATE_LIMIT
        previous = current
        if (warn) {
            Telemetry.event(
                "IrohNode", "Direct address count exceeds limit 32; use --iroh-bind-ipv4 and --iroh-announce",
                "count" attr current.size,
                level = Telemetry.Level.WARN,
            )
        }
        return warn
    }
}

internal suspend fun Endpoint.announceExternal(addresses: List<String>) {
    for (address in addresses) {
        try {
            addExternalAddr(address)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: computer.iroh.IrohException) {
            Telemetry.event(
                "IrohNode", "announce.failed", "error" attr failure.javaClass.simpleName,
                level = Telemetry.Level.WARN,
            )
        }
    }
}
