package com.letta.mobile.data.chat.sentruns

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Exact live evidence for inputs sent into another message's turn. The coordinator serializes
 * changes under its lifecycle mutex. The pipeline may query [tracks] from outside that mutex.
 */
internal class FollowUpRuns(private val ledger: SentRunLedger) {
    private val entries = MutableStateFlow<Map<SentMessageId, FollowUp>>(emptyMap())

    private data class FollowUp(
        val owner: SentMessageId,
        val conversation: String,
        val tracked: Boolean = false,
        val evidence: Set<SentRunId> = emptySet(),
        val settledFailure: Boolean? = null,
    )

    fun tracks(id: SentMessageId): Boolean = entries.value[id]?.tracked == true

    fun reserve(id: SentMessageId, owner: SentMessageId, conversation: String) {
        entries.update { it + (id to FollowUp(owner, conversation)) }
    }

    /** Only an exact echo or a row stamped with this message id can establish a pairing. */
    fun row(message: String?, run: String?, conversation: String?) {
        val id = message?.let(::SentMessageId) ?: return
        val item = entries.value[id] ?: return
        if (conversation != null && conversation != item.conversation) return
        val observed = run?.takeIf { it.isNotBlank() }?.let(::SentRunId) ?: return
        if (item.tracked) {
            ledger.paired(id, observed, item.settledFailure)
        } else {
            entries.update { it + (id to item.copy(evidence = item.evidence + observed)) }
        }
    }

    /** Keep possible deliveries too. A refusal or unsupported probe leaves no attribution. */
    fun resolve(id: SentMessageId, deliveredOrUnknown: Boolean) {
        val item = entries.value[id] ?: return
        if (!deliveredOrUnknown) {
            entries.update { it - id }
            return
        }
        val tracked = item.copy(tracked = true, evidence = emptySet())
        entries.update { (it + (id to tracked)).bounded() }
        item.evidence.forEach { ledger.paired(id, it, item.settledFailure) }
    }

    /** A terminal can precede the acknowledgement or echo. Later pairings stay ended. */
    fun settle(owner: SentMessageId, failed: Boolean) {
        val owned = entries.value.filterValues { it.owner == owner && it.settledFailure == null }
        if (owned.isEmpty()) return
        entries.update { (it + owned.mapValues { (_, item) -> item.copy(settledFailure = failed) }).bounded() }
        owned.keys.forEach { ledger.ended(it, failed) }
    }

    private fun Map<SentMessageId, FollowUp>.bounded(): Map<SentMessageId, FollowUp> {
        val settled = filterValues { it.tracked && it.settledFailure != null }
        return this - settled.keys.toList().dropLast(MAX_SENT_MESSAGES)
    }
}
