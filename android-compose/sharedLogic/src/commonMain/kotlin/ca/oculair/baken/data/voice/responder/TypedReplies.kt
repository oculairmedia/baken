package ca.oculair.baken.data.voice.responder

import ca.oculair.baken.data.voice.engine.VoiceReplyEvent

/** Local sends first observed during this call, excluding the voice responder's own sends. */
internal class TypedReplies(start: VoiceChatState) {
    private val conversation = start.conversation
    private val excluded = (start.startedRuns.keys + start.queued + start.rows.mapNotNull { it.clientMessageId }).toMutableSet()
    private val trackers = mutableMapOf<ClientMessageId, ChatReplyTracker>()

    private val active = mutableSetOf<ClientMessageId>()

    fun advance(state: VoiceChatState, voiced: Set<ClientMessageId>): List<VoiceReplyEvent> = buildList {
        if (state.conversation != conversation) return@buildList
        for (id in state.startedRuns.keys) {
            if (id in excluded || id in voiced) continue
            val tracker = trackers.getOrPut(id) { ChatReplyTracker(state, id) }
            val deltas = tracker.deltas(state)
            if (deltas.isNotEmpty()) active.add(id)
            if (id !in active) continue
            addAll(deltas)
            if (tracker.partEnded(state)) add(VoiceReplyEvent.PartEnded)
            if (!tracker.running(state) && !tracker.queued(state)) {
                active.remove(id)
                add(VoiceReplyEvent.Completed)
            }
        }
    }
}
