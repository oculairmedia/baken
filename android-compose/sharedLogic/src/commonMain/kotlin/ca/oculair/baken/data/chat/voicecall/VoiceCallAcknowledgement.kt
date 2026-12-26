package ca.oculair.baken.data.chat.voicecall

/**
 * What one row of a conversation is to the hide rule: the journal entry of a call, a prompt that opens another turn, a
 * thought, a row that names no turn (a step's bookkeeping), a reply's text, an action (a tool call, an approval, a
 * card, an attachment, an error), or a row too large to read yet.
 */
sealed interface VoiceCallTurnRow {
    /** A voice call's journal entry: it opens the agent's acknowledgement turn. */
    data object Entry : VoiceCallTurnRow

    /** Any other turn opener: the person's prompt, a background report, a compaction. */
    data object Prompt : VoiceCallTurnRow

    /** The agent's reasoning. */
    data object Thought : VoiceCallTurnRow

    /** Bookkeeping inside a turn (a stop reason, usage): neither said nor done. */
    data object Neutral : VoiceCallTurnRow

    /** The agent's reply text. */
    data class Reply(val text: String) : VoiceCallTurnRow

    /** Anything the agent did besides talking. */
    data object Action : VoiceCallTurnRow

    /**
     * A row that exists but cannot be read yet (a body too large to decode inline, deferred to its card). What it is, a
     * prompt, a reply or an action, is unknown, so the turn it lies in is never judged and stays whole.
     */
    data object Undecoded : VoiceCallTurnRow
}

/**
 * The hide rule for the agent's answer to a voice call's journal entry. The App Server cannot add a message to a
 * conversation without a turn, so filing a call starts one, and the entry tells the agent to answer only "Noted.". That
 * answer is bookkeeping, not conversation: when it is a bare acknowledgement it is hidden from the timeline and raises no
 * notification.
 *
 * Which rows answer an entry is decided by turn linkage, the same prompt adjacency the host's turn ledger assigns turns by:
 * every row after the entry until the next turn opener is that turn's. The words only decide whether the agent said
 * anything real. A bare acknowledgement is reply text of at most [MAX_CHARS] characters (trimmed and joined) with no
 * [VoiceCallTurnRow.Action] in the turn; its thoughts are hidden with it. A longer reply or any action means the agent
 * said or did something real despite the instruction, so the whole turn stays visible: hiding it would hide a real reply.
 * Whatever cannot be read ([VoiceCallTurnRow.Undecoded]) or paired with its entry stays visible too: the rule hides only
 * what it can prove is a bare acknowledgement.
 */
internal object VoiceCallAcknowledgement {
    /** The longest reply text that still counts as a bare acknowledgement ("Noted.", "Noted, thanks."). */
    const val MAX_CHARS: Int = 40

    /** Whether [replyText], the turn's reply text joined, is a bare acknowledgement. */
    fun isBare(replyText: String): Boolean = replyText.trim().length <= MAX_CHARS

    /**
     * The indices of [chronological] (oldest first) that belong to a bare acknowledgement turn, each row read by [rowOf].
     * An entry with no answer yet hides nothing; the entry itself is never in the result. [complete] says the list holds
     * the conversation's newest row: when false (a page with newer rows after it), a turn that runs to the list's end may
     * continue past it, so it is not judged and stays visible.
     */
    fun <T> hiddenIndices(chronological: List<T>, complete: Boolean = true, rowOf: (T) -> VoiceCallTurnRow): Set<Int> {
        val rows = chronological.map(rowOf)
        val hidden = LinkedHashSet<Int>()
        var index = 0
        while (index < rows.size) {
            if (rows[index] != VoiceCallTurnRow.Entry) {
                index++
                continue
            }
            val end = turnEnd(rows, index + 1)
            val turn = index + 1 until end
            val judged = complete || end < rows.size
            if (judged && isBareTurn(turn.map { rows[it] })) hidden += turn
            index = end
        }
        return hidden
    }

    private fun turnEnd(rows: List<VoiceCallTurnRow>, from: Int): Int {
        var end = from
        while (end < rows.size) {
            if (rows[end] == VoiceCallTurnRow.Entry || rows[end] == VoiceCallTurnRow.Prompt) break
            end++
        }
        return end
    }

    private fun isBareTurn(turn: List<VoiceCallTurnRow>): Boolean {
        if (turn.any { it == VoiceCallTurnRow.Action || it == VoiceCallTurnRow.Undecoded }) return false
        return isBare(turn.filterIsInstance<VoiceCallTurnRow.Reply>().joinToString(" ") { it.text.trim() })
    }
}
