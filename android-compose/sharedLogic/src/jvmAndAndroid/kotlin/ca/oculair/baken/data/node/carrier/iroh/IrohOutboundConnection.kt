package ca.oculair.baken.data.node.carrier.iroh

import ca.oculair.baken.data.node.carrier.NodeLinkClosure
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import ca.oculair.baken.data.transport.iroh.IrohSelectedPathTelemetry
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import ca.oculair.baken.util.runCatchingCancellable
import computer.iroh.Connection
import computer.iroh.PathChangeCallback
import computer.iroh.PathEvent
import computer.iroh.PathEventCallback
import computer.iroh.PathSnapshot
import computer.iroh.WatchHandle
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Only the dialling end monitors the outgoing path. Neither task outlives its link. */
internal fun IrohLinkCore.observeOutbound(connection: Connection) {
    val lifetime = scope.coroutineContext.job
    startKeepAlive { connection.sendDatagram(it) }
    val timeline = LinkPathTimeline("IrohTransport")
    scope.launch { connection.observePaths(lifetime, timeline) }
    whenEnded {
        val reason = when (closure.value) {
            NodeLinkClosure.NORMAL -> "closed"
            NodeLinkClosure.LOST -> "lost"
            NodeLinkClosure.PEER_REVOKED -> "peer_revoked"
            NodeLinkClosure.AUTH_FAILURES -> "auth_failures"
            else -> "other"
        }
        timeline.end(connection, reason)
        Telemetry.event("IrohTransport", "connection.closed", "reason" attr reason)
    }
}

/** A datagram keeps an idle QUIC path warm. Only an answered RPC proves the peer is alive. */
internal fun IrohLinkCore.startKeepAlive(send: suspend (ByteArray) -> Unit) = scope.launch {
    val packet = byteArrayOf(0)
    while (isActive) {
        delay(15.seconds)
        if (runCatchingCancellable { send(packet) }.isFailure) {
            Telemetry.event("IrohTransport", "keepalive.stopped")
            break
        }
    }
}

private suspend fun Connection.observePaths(lifetime: Job, timeline: LinkPathTimeline) {
    val selection = IrohSelectedPathTelemetry()
    val initial = runCatching { paths() }.getOrDefault(emptyList())
    timeline.observe(initial)
    selection.onConnect(initial)
    reportPaths("connect.ok", initial)
    val snapshots = attachWatcher("paths") {
        watchPaths(object : PathChangeCallback {
            override suspend fun onChange(paths: List<PathSnapshot>) {
                if (!lifetime.isActive) return
                timeline.observe(paths)
                selection.onPathsChanged(paths)
                reportPaths("paths.changed", paths)
            }
        })
    } ?: return
    // Each handle owns a native watcher. Keep both reachable until the link cancels this job.
    snapshots.use {
        if (!lifetime.isActive) return
        val events = observePathEvents(lifetime) ?: return
        events.use { awaitCancellation() }
    }
}

private fun Connection.observePathEvents(lifetime: Job): WatchHandle? =
    attachWatcher("path_events") {
        watchPathEvents(object : PathEventCallback {
            override suspend fun onEvent(event: PathEvent) {
                if (!lifetime.isActive) return
                val fields = IrohDiagnostics.pathEventAttributes(event).filter { it.first in PATH_EVENT_FIELDS }
                Telemetry.event("IrohTransport", "path.event", attrs = fields.toTypedArray())
            }
        })
    }

private val PATH_EVENT_FIELDS = setOf("event", "pathKind", "missed", "lostPackets", "lostBytes")

private fun reportPaths(name: String, paths: List<PathSnapshot>) {
    val summary = IrohDiagnostics.summarizePaths(paths)
    Telemetry.event(
        "IrohTransport", name,
        "selectedPathKind" attr summary.selectedKind,
        "pathCount" attr summary.pathCount,
        "relayPathCount" attr summary.relayPathCount,
        "directPathCount" attr summary.directPathCount,
        "rttMs" attr summary.selectedRttMs,
        "lostPackets" attr summary.lostPackets,
        "lostBytes" attr summary.lostBytes,
    )
}

private inline fun attachWatcher(name: String, install: () -> WatchHandle): WatchHandle? =
    runCatching(install)
        .onSuccess { Telemetry.event("IrohTransport", "$name.watch.attached") }
        .onFailure { Telemetry.event("IrohTransport", "$name.watch_failed", "class" attr it::class.simpleName) }
        .getOrNull()
