package ca.oculair.baken.data.transport.api

import kotlinx.coroutines.Job
import ca.oculair.baken.data.transport.ServerFrame

/** Synchronous tap before lossy fan-out; overlapping trusted graph generations drain independently. */
class ChannelTurnEventTap(
    private val logicalRun: (ServerFrame.TurnStarted) -> ca.oculair.baken.runtime.RunId,
    private val abort: suspend (ca.oculair.baken.data.model.AgentId, ca.oculair.baken.runtime.ConversationId,
        ca.oculair.baken.runtime.RunId) -> Boolean,
) : RuntimeTurnEventSource {
    private val observers = java.util.concurrent.CopyOnWriteArraySet<
        (ca.oculair.baken.runtime.RuntimeEventDraft, ca.oculair.baken.runtime.RunId, ca.oculair.baken.runtime.RunId?) -> Unit
    >()
    private val turnScopes = java.util.concurrent.ConcurrentHashMap<String, ca.oculair.baken.runtime.RuntimeEventDraft>()
    private val hostObservers = java.util.concurrent.CopyOnWriteArraySet<(HostTurnRecord) -> Unit>()
    private val hostLock = Any()
    private val openHostTurns = mutableMapOf<ca.oculair.baken.runtime.RunId, MutableMap<Job?, HostTurnRecord>>()
    private val latestHostTurns = mutableMapOf<ca.oculair.baken.runtime.RunId, HostTurnRecord>()
    /** Turns whose stream this client lost: their synthetic `failed` terminal is a detach, not the turn's end. */
    private val lostTurns = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Register a session observer and return its independent detach action. */
    override fun observeTurns(
        observer: (ca.oculair.baken.runtime.RuntimeEventDraft, ca.oculair.baken.runtime.RunId,
            ca.oculair.baken.runtime.RunId?) -> Unit,
    ): () -> Unit {
        check(observers.add(observer)) { "Session already has this turn observer" }
        return { observers.remove(observer) }
    }

    /** Register a session observer of the host's turn records and return its independent detach action. */
    override fun observeHostTurns(observer: (HostTurnRecord) -> Unit): () -> Unit {
        updateHostTurns {
            check(hostObservers.add(observer)) { "Session already has this host turn observer" }
            latestHostTurns.values.forEach { record ->
                hostNotifications.addLast {
                    if (observer in hostObservers) {
                        runCatching { observer(record) }.onFailure { hostObservers.remove(observer) }.getOrThrow()
                    }
                }
            }
        }
        return { hostObservers.remove(observer) }
    }

    /** Hand every session observer the host's record of one conversation's turns. */
    override fun reportHostTurns(records: List<HostTurnRecord>) = reportOwnedTurns(null, records)

    internal fun reportOwnedTurns(reporter: Job?, records: List<HostTurnRecord>) = updateHostTurns {
        records.forEach { record ->
            val id = record.logicalRunId
            when (record.state) {
                HostTurnState.Open -> {
                    openHostTurns.getOrPut(id) { mutableMapOf() }[reporter] = record
                    latestHostTurns[id] = record
                    enqueue(record)
                }
                HostTurnState.Unobserved -> release(reporter, record)
                else -> {
                    openHostTurns.remove(id)
                    latestHostTurns.remove(id)
                    enqueue(record)
                }
            }
        }
    }

    internal fun retireOwnedTurns(reporter: Job) = updateHostTurns {
        openHostTurns.values.mapNotNull { it[reporter] }.forEach { record ->
            release(reporter, record.copy(state = HostTurnState.Unobserved))
        }
    }

    private fun release(reporter: Job?, record: HostTurnRecord) {
        val owners = openHostTurns[record.logicalRunId]
        if (owners != null) {
            owners.remove(reporter) ?: return
            if (owners.isNotEmpty()) return
        }
        openHostTurns.remove(record.logicalRunId)
        enqueue(latestHostTurns.remove(record.logicalRunId)?.copy(state = record.state) ?: record)
    }

    private val hostNotifications = ArrayDeque<() -> Unit>()
    private var delivering = false

    private fun enqueue(record: HostTurnRecord, recipients: List<(HostTurnRecord) -> Unit> = hostObservers.toList()) {
        recipients.forEach { recipient ->
            hostNotifications.addLast { if (recipient in hostObservers) recipient(record) }
        }
    }

    // Preserve report/replay order without calling back into another tap's authority under hostLock.
    private fun updateHostTurns(update: () -> Unit) {
        synchronized(hostLock) {
            update()
            if (delivering || hostNotifications.isEmpty()) return
            delivering = true
        }
        drainHostNotifications()
    }

    private fun drainHostNotifications() {
        var firstFailure: Throwable? = null
        while (true) {
            val next = synchronized(hostLock) {
                hostNotifications.removeFirstOrNull().also { if (it == null) delivering = false }
            } ?: break
            val failure = runCatching(next).exceptionOrNull()
            if (firstFailure == null) firstFailure = failure
        }
        firstFailure?.let { throw it }
    }

    /** Abort only the supplied agent, conversation, and server run when the engine accepts it. */
    override suspend fun abortExact(
        agent: ca.oculair.baken.data.model.AgentId,
        conversation: ca.oculair.baken.runtime.ConversationId,
        run: ca.oculair.baken.runtime.RunId,
    ): Boolean = abort(agent, conversation, run)

    /** Capture lifecycle scope before the frame is offered to presentation consumers. */
    fun publish(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.TurnStarted -> {
                val draft = ca.oculair.baken.runtime.RuntimeEventDraft(
                    backendId = ca.oculair.baken.runtime.BackendId("channel"),
                    runtimeId = ca.oculair.baken.runtime.RuntimeId(logicalRun(frame).value),
                    agentId = ca.oculair.baken.data.model.AgentId(frame.agentId),
                    conversationId = ca.oculair.baken.runtime.ConversationId(frame.conversationId),
                    runId = ca.oculair.baken.runtime.RunId(frame.runId),
                    source = ca.oculair.baken.runtime.RuntimeEventSource.ExternalTransport,
                    payload = ca.oculair.baken.runtime.RuntimeEventPayload.RunLifecycleChanged(
                        ca.oculair.baken.runtime.RuntimeRunStatus.Started,
                    ),
                )
                turnScopes[frame.turnId] = draft
                publishDraft(draft, ca.oculair.baken.runtime.RunId(draft.runtimeId.value))
            }
            is ServerFrame.TurnDone -> {
                val scope = turnScopes[frame.turnId] ?: return
                val lost = lostTurns.remove(frame.turnId)
                val status = when (frame.status) {
                    "completed" -> ca.oculair.baken.runtime.RuntimeRunStatus.Completed
                    "cancelled" -> ca.oculair.baken.runtime.RuntimeRunStatus.Cancelled
                    "failed" -> ca.oculair.baken.runtime.RuntimeRunStatus.Failed
                    else -> return
                }
                val reason = ca.oculair.baken.data.runtime.SESSION_LOST_TERMINAL_REASON.takeIf {
                    lost && status == ca.oculair.baken.runtime.RuntimeRunStatus.Failed
                }
                publishDraft(scope.copy(runId = ca.oculair.baken.runtime.RunId(frame.runId),
                    payload = ca.oculair.baken.runtime.RuntimeEventPayload.RunLifecycleChanged(status, reason)),
                    ca.oculair.baken.runtime.RunId(scope.runtimeId.value))
            }
            // The connection_lost error precedes the turn's synthetic failed terminal on every session-loss path.
            is ServerFrame.Error -> frame.turnId
                ?.takeIf { frame.code == ca.oculair.baken.data.runtime.TurnFailureNotices.CONNECTION_LOST_KIND }
                ?.let(lostTurns::add)
            else -> Unit
        }
    }

    /** Deliver an engine or observer draft under its stable command and exact server identities. */
    fun publishDraft(draft: ca.oculair.baken.runtime.RuntimeEventDraft, logical: ca.oculair.baken.runtime.RunId) {
        val server = draft.runId?.takeUnless { it.value.startsWith("iroh-run-") }
        observers.forEach { it(draft, logical, server) }
    }
    /** Engine-backed tap construction for channel hosts. */
    companion object {
        /** Bind the tap to the currently captured engine while retaining exact-run acceptance checks. */
        fun fromEngine(
            logicalRun: (ServerFrame.TurnStarted) -> ca.oculair.baken.runtime.RunId,
            engine: suspend () -> ca.oculair.baken.data.runtime.AppServerTurnEngine?,
        ): ChannelTurnEventTap {
            return ChannelTurnEventTap(logicalRun, abort = { agent, conversation, run ->
                engine()?.let { current ->
                    ca.oculair.baken.data.controller.AppServerRunControls(current).stop(
                        agent, ca.oculair.baken.data.model.ConversationId(conversation.value), run,
                    )
                } ?: false
            })
        }
    }

}
