package ca.oculair.baken.data.controller.node.iroh.voice.v2.decision

import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.DelegationResult
import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.Delegations
import ca.oculair.baken.data.voice.backend.port.ToolCallId
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The updates monitor protects all task state. Never call the gate or suspend under it. */
internal class RunningDelegation(
    private val scope: CoroutineScope,
    private val delegations: Delegations,
    private val send: suspend (BackendEvent) -> Unit,
    private val stop: suspend (ToolCallId, DelegationResult.Text) -> Unit,
) {
    private val updates = mutableMapOf<ToolCallId, Job>()
    private val stopped = mutableSetOf<ToolCallId>()
    private val running = mutableMapOf<ToolCallId, String?>()
    private val quiet = mutableSetOf<ToolCallId>()
    private val jobs = mutableListOf<Job>()

    fun started(id: ToolCallId, item: String?) = synchronized(updates) { running[id] = item }

    fun silence(id: ToolCallId? = null) = synchronized(updates) {
        if (id == null) quiet += running.keys else quiet += id
    }

    fun audible(id: ToolCallId) = synchronized(updates) { id !in quiet }

    fun cancel() = synchronized(updates) { jobs.toList() }.forEach { it.cancel() }

    fun judge(id: ToolCallId, judge: LiveLineJudge, text: String, context: String?, lookup: () -> Unit) {
        val job = synchronized(updates) {
            val previous = updates[id]
            jobs.removeAll { it.isCompleted }
            scope.launch(start = CoroutineStart.LAZY) {
                val outcome = judge.judge(text, context, running = true).outcome
                if (outcome == LiveLineOutcome.PASS) lookup()
                previous?.join()
                update(id, outcome, text)
            }.also { updates[id] = it; jobs += it }
        }
        job.start()
    }

    private suspend fun update(id: ToolCallId, outcome: LiveLineOutcome, text: String) {
        val cancel = outcome == LiveLineOutcome.CANCEL
        if (!cancel && outcome != LiveLineOutcome.UPDATE) return
        if (synchronized(updates) { id in stopped } || !delegations.update(id, text)) return
        if (cancel) {
            synchronized(updates) {
                stopped += id
                quiet += id
                running.remove(id)
            }
            stop(id, DelegationResult.Text("I've passed on your request to stop."))
            return
        }
        val item = synchronized(updates) { running[id] }
        val notice = "Update passed on. Acknowledge it; do not say you are waiting."
        send(BackendEvent(type = BackendEventType.TOOL_PROGRESS, callId = id.value, text = notice, inReplyTo = item))
    }

    suspend fun finish(id: ToolCallId, result: DelegationResult): Boolean {
        val pending = synchronized(updates) { updates.remove(id) }
        if (result is DelegationResult.Failed && result.code == "voice.delegation_timeout") pending?.cancel()
        pending?.join()
        return synchronized(updates) {
            running.remove(id)
            quiet -= id
            !stopped.remove(id)
        }
    }
}
