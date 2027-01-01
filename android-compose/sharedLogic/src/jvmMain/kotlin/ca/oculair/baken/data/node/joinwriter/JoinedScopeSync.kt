package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.runtime.LoopPhase
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class ScopeSync(private var discoveredOnStream: Boolean = false) {
    private val retry = JoinedBackoff()
    private var request: String? = null
    private var deadline = 0L
    private var sawProcesses = false
    private var sawSubagents = false
    private var sawLoop = false
    private var uncertain = true
    private var sequence = Long.MIN_VALUE
    private var synced = false
    private var misses = 0
    var present = true
        private set
    val pending get() = request != null
    val busy get() = !synced || uncertain

    fun updatePresence(onDisk: Boolean, running: Boolean, observedBusy: Boolean) {
        if (onDisk) {
            discoveredOnStream = false
            misses = 0
        } else if (discoveredOnStream) {
            misses = (misses + 1).coerceAtMost(2)
        }
        present = onDisk || running || observedBusy || (discoveredOnStream && (misses < 2 || busy))
    }

    fun newGeneration() = ScopeSync(discoveredOnStream).also {
        it.present = present
        it.misses = misses
    }

    fun ready(now: Long) = present && !synced && !pending && retry.ready(now)

    fun begin(now: Long): String = UUID.randomUUID().toString().also {
        request = it
        sawProcesses = false
        sawSubagents = false
        sawLoop = false
        deadline = now + TimeUnit.SECONDS.toNanos(10)
    }

    fun expire(now: Long) {
        if (request != null && now - deadline >= 0) fail(now)
    }

    fun loop(frame: AppServerInboundFrame.UpdateLoopStatus) {
        if (frame.eventSeq <= sequence) return
        sequence = frame.eventSeq
        sawLoop = true
        val status = frame.loopStatus
        uncertain = status.status == LoopPhase.Indeterminate.wire ||
            (status.status in setOf("WAITING_ON_INPUT", "IDLE") && status.activeRunIds.isNotEmpty())
    }

    fun processes(frame: AppServerInboundFrame.UpdateDeviceStatus) {
        val status = frame.deviceStatus
        sawProcesses = (status["background_processes"] ?: status["backgroundProcesses"]) is kotlinx.serialization.json.JsonArray
    }

    fun subagents() { sawSubagents = true }

    fun answer(frame: AppServerInboundFrame.SyncResponse, requireWorkers: Boolean = false): Boolean {
        val now = System.nanoTime()
        expire(now)
        if (frame.requestId != request) return false
        synced = frame.success && sawLoop && (!requireWorkers || (sawProcesses && sawSubagents))
        if (synced) request = null else fail(now)
        return synced
    }

    private fun fail(now: Long) {
        request = null
        retry.defer(now)
    }
}

internal class JoinedBackoff {
    private var next: Long? = null
    private var seconds = 1L

    fun ready(now: Long) = next?.let { now - it >= 0 } ?: true

    fun defer(now: Long) {
        next = now + TimeUnit.SECONDS.toNanos(seconds)
        seconds = (seconds * 2).coerceAtMost(30)
    }

    fun reset() {
        next = null
        seconds = 1
    }
}
