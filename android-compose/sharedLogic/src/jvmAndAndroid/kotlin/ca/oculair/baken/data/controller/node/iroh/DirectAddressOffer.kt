package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val CANDIDATE_LIMIT = 32

/** Reports each new set of more than [CANDIDATE_LIMIT] offered addresses once: the other side learns no more than that. */
internal fun candidateWarning(): (List<String>) -> Boolean {
    val previous = AtomicReference(emptySet<String>())
    return { addresses ->
        val current = addresses.toSet()
        val warn = previous.getAndSet(current) != current && current.size > CANDIDATE_LIMIT
        if (warn) {
            Telemetry.event(
                "IrohNode", "direct_addresses.over_limit",
                "count" attr current.size, "limit" attr CANDIDATE_LIMIT,
                "hint" attr "use --iroh-bind-ipv4 and --iroh-announce",
                level = Telemetry.Level.WARN,
            )
        }
        warn
    }
}

/** Offers each of [addresses] through [add]; one that is refused is reported and does not stop the host. */
internal suspend fun announceExternal(addresses: List<String>, add: suspend (String) -> Unit) {
    for (address in addresses) {
        val failure = runCatching { add(address) }.exceptionOrNull() ?: continue
        currentCoroutineContext().ensureActive()
        if (failure is Error) throw failure
        Telemetry.event(
            "IrohNode", "announce.failed", "error" attr failure.javaClass.simpleName,
            level = Telemetry.Level.WARN,
        )
    }
}
