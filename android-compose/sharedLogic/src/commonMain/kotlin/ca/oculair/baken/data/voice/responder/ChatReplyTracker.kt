package ca.oculair.baken.data.voice.responder

import ca.oculair.baken.data.voice.engine.VoiceReplyEvent

import ca.oculair.baken.data.voice.VoiceText

/**
 * Follows the run that answers one sent message, by identity only.
 *
 * The message is [sent]; its run is whatever the session publishes in
 * [VoiceChatState.startedRuns] for that id (every provisional and durable id of the run). That
 * mapping is the single source of attribution: a row belongs to the reply only when its run id is
 * one of those ids. The confirmed user row's own run id is not used as a second source, because
 * the session publishes the pairing at the moment the run starts, which is earlier and does not
 * depend on how rows are confirmed. Nothing is inferred from text, position or timing. Until the
 * session publishes the run, nothing is spoken; if it never does, the responder fails as
 * UNATTRIBUTED.
 *
 * Not thread-safe: one tracker serves one reply's collection.
 */
internal class ChatReplyTracker(start: VoiceChatState, private val sent: ClientMessageId) {
    private val conversation: VoiceConversationKey? = start.conversation
    private val forwardedText = mutableMapOf<VoiceRowKey, String>()
    private val endedParts = mutableSetOf<VoiceRowKey>()

    /** The sent message's own row has appeared in the conversation. */
    fun anchored(state: VoiceChatState): Boolean = state.rows.any { it.clientMessageId == sent }

    /** The run the message started is published. */
    fun delivered(state: VoiceChatState): Boolean = ownRuns(state).isNotEmpty()

    /** Delivery is decided either way: delivered, or the conversation changed. */
    fun settled(state: VoiceChatState): Boolean = delivered(state) || conversationChanged(state)

    /** The session moved to another conversation. */
    fun conversationChanged(state: VoiceChatState): Boolean = conversation != null && state.conversation != conversation

    /** The message is still in the chat's send queue behind a run. */
    fun queued(state: VoiceChatState): Boolean = sent in state.queued

    /** The message's run is still in flight. */
    fun running(state: VoiceChatState): Boolean = ownRuns(state).any { it in state.activeRuns }

    /** The message's run failed. */
    fun failed(state: VoiceChatState): Boolean {
        val runs = ownRuns(state)
        return runs.any { it in state.failedRuns } || ownRows(state, runs).any { it.kind == VoiceRowKind.ERROR }
    }

    /** The run's assistant text added since the last call, or null when nothing new arrived. */
    fun advance(state: VoiceChatState): VoiceText? {
        val texts = ownRows(state, ownRuns(state)).filter { it.kind == VoiceRowKind.ASSISTANT_TEXT }
        val pieces = texts.mapNotNull(::newText)
        return if (pieces.isEmpty()) null else VoiceText(pieces.joinToString(""))
    }

    /**
     * True, once per assistant text row already spoken from, when a later row of the run follows it
     * (a tool call, reasoning, another message): that row's text is complete, so its last sentence
     * can be spoken now rather than when the run ends.
     */
    /** Preserve the row boundary even when several messages land in one update. */
    fun deltas(state: VoiceChatState): List<VoiceReplyEvent.Text> = ownRows(state, ownRuns(state))
        .filter { it.kind == VoiceRowKind.ASSISTANT_TEXT }
        .mapNotNull { row ->
            newText(row)?.let { delta ->
                VoiceReplyEvent.Text(VoiceText(delta)).apply { messageId = row.key.value.removePrefix("row:") }
            }
        }

    fun partEnded(state: VoiceChatState): Boolean {
        val rows = ownRows(state, ownRuns(state))
        val ended = rows.dropLast(1).filter { it.key in forwardedText && it.key !in endedParts }
        endedParts += ended.map { it.key }
        return ended.isNotEmpty()
    }

    /**
     * What the message's reply may have produced once its run was never attributed in [state]: the
     * runs of the rows after the message's own row, the runs in flight that no sent message claims,
     * and the message itself (for every row after it, up to the person's next, now or later).
     */
    fun unattributed(state: VoiceChatState): Unattributed {
        val claimed = state.startedRuns.values.flatten().toSet()
        val after = state.rows.dropWhile { it.clientMessageId != sent }.drop(1)
        val runs = after.mapNotNullTo((state.activeRuns - claimed).toMutableSet()) { it.runId }
        return Unattributed(messages = setOf(sent), runs = runs)
    }

    private fun ownRuns(state: VoiceChatState): Set<VoiceRunId> = state.startedRuns[sent].orEmpty()

    private fun ownRows(state: VoiceChatState, runs: Set<VoiceRunId>): List<VoiceChatRow> =
        if (runs.isEmpty()) emptyList() else state.rows.filter { row -> row.runId?.let { it in runs } == true }

    private fun newText(row: VoiceChatRow): String? {
        val previous = forwardedText[row.key]
        val content = row.text.value
        val prefix = previous.orEmpty()
        // Once forwarded, text may already be playing. Only a true append can extend it safely.
        if (content.length <= prefix.length || !content.startsWith(prefix)) return null
        val separator = if (previous == null && forwardedText.isNotEmpty()) MESSAGE_SEPARATOR else ""
        forwardedText[row.key] = content
        return separator + content.substring(prefix.length)
    }

    private companion object {
        const val MESSAGE_SEPARATOR = "\n"
    }
}
