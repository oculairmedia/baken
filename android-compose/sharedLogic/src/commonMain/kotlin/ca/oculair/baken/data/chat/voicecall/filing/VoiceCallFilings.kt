package ca.oculair.baken.data.chat.voicecall.filing

import ca.oculair.baken.data.chat.projection.chronologicalMessages
import ca.oculair.baken.data.chat.projection.endsWithVoiceCallAcknowledgement
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Which conversations are filing a live voice call, remembered per conversation. A finished-turn toast is decided after the
 * turn ends, and by then the conversation may no longer be the one on screen, so its messages are no longer held: the status
 * is taken while the turn's rows are in view and kept here, not read again at the end.
 *
 * A status is a claim about the newest turn only: the next look at that conversation replaces it, the first [consume]
 * spends it, and it is stale after [fresh] (long enough for the agent's whole acknowledgement turn), so a later real reply
 * is never taken for the filing of an earlier call. When in doubt the answer is "not filing", which announces.
 */
class VoiceCallFilings(
    private val fresh: Duration = 5.minutes,
    private val now: () -> Instant = { Clock.System.now() },
) {
    private class Filing(val at: Instant, val recheck: () -> Boolean)
    private val seen = MutableStateFlow<Map<ConversationId, Filing>>(emptyMap())

    /** Notes whether [messages] (a conversation's newest turn, oldest first) is a voice call being filed; no rows note nothing. */
    fun observe(conversationId: ConversationId, messages: List<UiMessage>) {
        if (messages.isEmpty()) return
        record(conversationId, endsWithVoiceCallAcknowledgement(messages))
    }

    private fun record(conversationId: ConversationId, filing: Boolean, recheck: () -> Boolean = { true }) {
        val time = now()
        seen.update { entries ->
            val current = entries.filterValues { time - it.at <= fresh }
            if (filing) current + (conversationId to Filing(time, recheck)) else current - conversationId
        }
    }

    /**
     * Notes the filing status of every conversation the shell opens, for as long as it is open: each presentation's live
     * rows are read under the conversation [selected] names when the presentation appears. Runs until cancelled.
     */
    suspend fun follow(presentations: Flow<CanonicalTimelinePresentation?>, selected: () -> ConversationId?) {
        presentations.collectLatest { presentation ->
            val conversationId = presentation?.conversationId ?: return@collectLatest
            if (selected() != conversationId) return@collectLatest
            if (presentation.isFeedBacked) {
                presentation.live.collect { rows -> observe(conversationId, chronologicalMessages(rows)) }
            } else {
                presentation.filingDecision.collect { decision ->
                    val (fence, filing) = decision ?: return@collect
                    record(conversationId, filing, presentation.filingRecheck(fence))
                }
            }
        }
    }

    /** Whether [conversationId]'s newest turn was a call being filed, and forgets that: one turn is judged once. */
    fun consume(conversationId: ConversationId): Boolean {
        while (true) {
            val snapshot = seen.value
            val noted = snapshot[conversationId] ?: return false
            if (seen.compareAndSet(snapshot, snapshot - conversationId)) {
                return now() - noted.at <= fresh && noted.recheck()
            }
        }
    }
}
