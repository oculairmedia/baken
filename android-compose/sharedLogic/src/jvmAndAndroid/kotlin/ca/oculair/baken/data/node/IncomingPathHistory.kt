package ca.oculair.baken.data.node

import ca.oculair.baken.data.node.carrier.iroh.LinkPathTimeline
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import ca.oculair.baken.util.TelemetryValue
import ca.oculair.baken.util.attr
import computer.iroh.Connection
import computer.iroh.PathChangeCallback
import computer.iroh.PathSnapshot
import computer.iroh.WatchHandle

/** Per accepted link. QUIC can discard its paths before it supplies the final loss counters. */
internal class IncomingPathHistory : PathChangeCallback {
    val timeline = LinkPathTimeline("IrohNode")
    private var initial = "unknown"
    private var last = "unknown"
    private var changes = 0

    fun watch(connection: Connection): WatchHandle? {
        observe(runCatching { connection.paths() }.getOrDefault(emptyList()))
        return runCatching { connection.watchPaths(this) }.getOrNull()
    }

    override suspend fun onChange(paths: List<PathSnapshot>) = observe(paths)

    @Synchronized
    private fun observe(paths: List<PathSnapshot>) {
        timeline.observe(paths)
        // An available path is not necessarily carrying traffic. Ignore empty teardown snapshots.
        val selected = paths.firstOrNull { it.isSelected } ?: return
        val kind = IrohDiagnostics.pathKind(selected.isRelay, selected.isIp)
        if (kind == "unknown" || kind == last) return
        if (last == "unknown") initial = kind else changes++
        last = kind
    }

    @Synchronized
    fun attributes(watching: Boolean): List<Pair<String, TelemetryValue>> = listOf(
        "initialPathKind" attr initial,
        "lastSelectedPathKind" attr last,
        "pathKindChanges" attr changes,
        "pathWatcherAttached" attr watching,
    )
}
