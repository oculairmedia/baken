package ca.oculair.baken.data.transport.api

import kotlinx.coroutines.Job

/** Session event tap installed before a conversation is exposed; disposal never stops a turn. */
interface RuntimeTurnEventSource {
    /** Register one session observer; the returned disposer removes only that registration. */
    fun observeTurns(
        observer: (ca.oculair.baken.runtime.RuntimeEventDraft, ca.oculair.baken.runtime.RunId, ca.oculair.baken.runtime.RunId?) -> Unit,
    ): () -> Unit

    /** Register one observer of the host's turn records; the returned disposer removes only that registration. */
    fun observeHostTurns(observer: (HostTurnRecord) -> Unit): () -> Unit

    /** Deliver the host's turn records from the live feed or the running-turn replay on viewer attach. */
    fun reportHostTurns(records: List<HostTurnRecord>)

    /** Captured, non-null server identity only; true requires authoritative acceptance. */
    suspend fun abortExact(
        agent: ca.oculair.baken.data.model.AgentId,
        conversation: ca.oculair.baken.runtime.ConversationId,
        run: ca.oculair.baken.runtime.RunId,
    ): Boolean
}

internal expect fun RuntimeTurnEventSource.reportFeedTurns(reporter: Job, records: List<HostTurnRecord>)

internal expect fun RuntimeTurnEventSource.retireFeedTurns(reporter: Job)
