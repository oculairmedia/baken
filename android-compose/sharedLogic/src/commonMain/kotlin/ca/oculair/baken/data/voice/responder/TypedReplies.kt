package ca.oculair.baken.data.voice.responder

import ca.oculair.baken.data.voice.engine.IncomingReply
import ca.oculair.baken.data.voice.engine.VoiceReplyEvent

/** Local sends first observed during this call, excluding the voice responder's own sends. */
internal class TypedReplies(start: VoiceChatState) {
    private val conversation = start.conversation
    private val excluded = (start.startedRuns.keys + start.queued + start.rows.mapNotNull { it.clientMessageId }).toMutableSet()
    private val trackers = mutableMapOf<ClientMessageId, ChatReplyTracker>()

    private val active = mutableMapOf<ClientMessageId, Long>()
    private var nextOwner = 0L

    fun advance(state: VoiceChatState, voiced: Set<ClientMessageId>): List<IncomingReply> = buildList {
        if (state.conversation != conversation) return@buildList
        val local = state.startedRuns.keys - excluded - voiced
        for (id in local) addAll(progress(state, id))
    }

    private fun progress(state: VoiceChatState, id: ClientMessageId): List<IncomingReply> = buildList {
        val tracker = trackers.getOrPut(id) { ChatReplyTracker(state, id) }
        val deltas = tracker.deltas(state)
        if (deltas.isNotEmpty()) active.getOrPut(id) { --nextOwner }
        val owner = active[id] ?: return@buildList
        deltas.forEach { add(IncomingReply(it, owner)) }
        if (tracker.partEnded(state)) add(IncomingReply(VoiceReplyEvent.PartEnded, owner))
        if (!tracker.running(state) && !tracker.queued(state)) {
            active.remove(id)
            add(IncomingReply(VoiceReplyEvent.Completed, owner))
        }
    }
}
