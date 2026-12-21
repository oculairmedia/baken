package ca.oculair.baken.data.node.carrier.iroh

import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.TelemetryValue
import ca.oculair.baken.util.attr
import computer.iroh.Connection
import computer.iroh.PathSnapshot
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.TimeSource

/** A process-local link number joins transitions without identifying either endpoint. */
internal class LinkPathTimeline(private val tag: String, source: TimeSource = TimeSource.Monotonic) {
    private val number = next.incrementAndGet()
    private val start = source.markNow()
    private var since = 0L
    private var selection: PathSelection? = null
    private var ended = false

    @Synchronized
    fun observe(paths: List<PathSnapshot>) {
        if (ended) return
        val current = paths.firstOrNull { it.isSelected }?.let(::classify) ?: NO_PATH
        if (selection == current) return
        val now = start.elapsedNow().inWholeMilliseconds
        val previous = selection ?: NO_PATH
        Telemetry.event(tag, "path.timeline", attrs = timing(now) + arrayOf(
            "previousKind" attr previous.kind,
            "previousAddressType" attr previous.addressType,
            "pathKind" attr current.kind,
            "addressType" attr current.addressType,
        ))
        selection = current
        since = now
    }

    @Synchronized
    fun end(connection: Connection, reason: String) {
        if (ended) return
        ended = true
        val current = selection ?: NO_PATH
        Telemetry.event(tag, "path.ended", attrs = timing(start.elapsedNow().inWholeMilliseconds) + arrayOf(
            "pathKind" attr current.kind,
            "addressType" attr current.addressType,
            "reason" attr reason,
        ) + IrohDiagnostics.closeAttributes(connection))
    }

    private fun timing(now: Long): Array<Pair<String, TelemetryValue>> = arrayOf(
        "linkNumber" attr number,
        "epochMs" attr Telemetry.nowEpochMillis(),
        "elapsedMs" attr now,
        "previousDurationMs" attr (now - since),
    )

    private fun classify(path: PathSnapshot): PathSelection {
        val kind = IrohDiagnostics.pathKind(path.isRelay, path.isIp)
        val addressType = when {
            path.isRelay -> "relay"
            !path.isIp -> "unknown"
            path.remoteAddr.count { it == ':' } > 1 -> "ipv6"
            else -> "ipv4"
        }
        return PathSelection(kind, addressType)
    }

    private data class PathSelection(val kind: String, val addressType: String)

    private companion object {
        val next = AtomicLong()
        val NO_PATH = PathSelection("unknown", "unknown")
    }
}
