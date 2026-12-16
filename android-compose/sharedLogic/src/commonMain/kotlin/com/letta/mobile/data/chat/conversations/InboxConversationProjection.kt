package com.letta.mobile.data.chat.conversations

import com.letta.mobile.data.chat.projection.timelineEventToUiMessage
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.timeline.TimelineSyncLoop
import com.letta.mobile.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlin.time.Duration.Companion.seconds

/** Read-only inbox projection over the production timeline ingest path; it never writes into the home timeline. */
class InboxConversationProjection(
    session: ConversationLaneSession,
    private val conversation: ConversationId,
    agent: AgentId,
    scope: CoroutineScope,
) {
    private val transport = session.transport
    private var historyAfter: String? = null
    private val loop = TimelineSyncLoop(transport, conversation.value, scope, agentId = agent.value)

    /** Projected inbox messages, including typed sender provenance, from real stream/history frames. */
    val messages: Flow<List<UiMessage>> = loop.state.map { timeline ->
        timeline.events.mapNotNull { timelineEventToUiMessage(it, agent.value) }
    }

    /** Reconciles all stored pages as well as live frames, including arrivals missed while this panel was closed. */
    suspend fun refreshWhileActive(scope: CoroutineScope) {
        while (scope.isActive) {
            runCatchingCancellable { readPages() }
            delay(5.seconds)
        }
    }

    private suspend fun readPages() {
        var after = historyAfter
        do {
            val page = transport.listConversationMessages(conversation, limit = PAGE_SIZE, after = after, order = "asc")
            page.forEach { loop.ingestStreamEvent(it, source = "inbox.history") }
            val next = page.lastOrNull()?.id
            check(next == null || next != after) { "Inbox message cursor did not advance" }
            if (next != null) historyAfter = next
            after = next
        } while (page.size == PAGE_SIZE)
    }

    /** Ends the read-only observer together with its owning shell or agent selection. */
    fun close() = loop.close()

    private companion object {
        const val PAGE_SIZE = 100
    }
}
