package ca.oculair.baken.data.timeline.session

import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator
import ca.oculair.baken.data.timeline.api.TimelineExternalTransportWriter
import ca.oculair.baken.data.timeline.signals.TimelineTurnSignal
import kotlinx.coroutines.CancellationException
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One live fence per conversation, even if a local and a remote turn overlap. */
internal class CanonicalTurnReceiver(
    private val coordinator: CanonicalTimelineCoordinator,
    private val owner: CanonicalTimelineCoordinator.Owner,
    private val writer: TimelineExternalTransportWriter,
    private val streaming: kotlinx.coroutines.flow.MutableStateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false),
) {
    private val scope = owner.selection.scope
    private val active = mutableSetOf<String>()
    private val lock = Mutex()

    /** Only the first local input owns the send flow; subsequent inputs belong to the host. */
    suspend fun beginInput(key: String): Boolean = lock.withLock {
        if (active.isNotEmpty() || owner.localInput.value != null) return@withLock false
        start(key)
        owner.localInput.value = key
        true
    }

    suspend fun close() = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        lock.withLock {
            if (active.isNotEmpty() && owner.localInput.value == null) coordinator.completeExternal(owner)
            active.retainAll(setOfNotNull(owner.localInput.value))
            streaming.value = false
        }
    }

    suspend fun endInput(key: String, clean: Boolean) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        try {
            accept(TimelineTurnSignal.Finished(key, clean))
        } finally {
            owner.localInput.compareAndSet(key, null)
        }
    }

    suspend fun accept(signal: TimelineTurnSignal<LettaMessage>) = lock.withLock {
        when (signal) {
            is TimelineTurnSignal.Started -> start(signal.key)
            is TimelineTurnSignal.Delta -> {
                start(signal.key)
                writer.ingestExternalTransportMessage(scope.agentId, scope.conversationId, signal.message)
            }
            is TimelineTurnSignal.Finished -> finish(signal)
            TimelineTurnSignal.Reconnected -> reconnect()
        }
    }

    private suspend fun start(key: String) {
        if (active.isEmpty()) writer.turnStarted(scope.agentId, scope.conversationId, key, null)
        active.add(key)
        streaming.value = true
    }

    private suspend fun finish(signal: TimelineTurnSignal.Finished) {
        if (active.remove(signal.key) && active.isEmpty()) {
            streaming.value = false
            writer.turnEnded(scope.agentId, scope.conversationId, signal.clean)
            repair()
        }
    }

    private suspend fun reconnect() {
        if (active.isNotEmpty()) {
            writer.turnEnded(scope.agentId, scope.conversationId, false)
            active.clear()
            streaming.value = false
        }
        repair()
    }

    private suspend fun repair() {
        try {
            coordinator.reconcileRecent(owner)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Telemetry.error("MemoryChat", "recent.repair.failed", failure)
        }
    }
}
