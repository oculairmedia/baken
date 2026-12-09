package com.letta.mobile.data.shellstate.drafts

import com.letta.mobile.data.shellstate.ComposerDraftKeys
import com.letta.mobile.data.shellstate.HostComposerDrafts
import com.letta.mobile.data.shellstate.ShellStateEditOutcome
import com.letta.mobile.data.shellstate.ShellStateEntry
import com.letta.mobile.data.shellstate.shared.SharedShellState
import com.letta.mobile.data.shellstate.shared.ShellStateState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * [HostComposerDrafts] over the shared shell state client ([SharedShellState]), the same one every other area uses.
 * The owner of [shell] runs it ([SharedShellState.run]); this class only reads its document and proposes edits.
 *
 * A save that would take the document past [ComposerDraftKeys.MAX_SAVED_DRAFTS] drafts removes the least recently
 * written other drafts in the same proposal, so the host takes both or neither. A write that conflicts with another
 * device's write of the same draft is proposed once more on the document the conflict re-read; a save or a clear that
 * would change nothing is not sent at all.
 */
class SharedShellComposerDrafts(private val shell: SharedShellState) : HostComposerDrafts {
    override fun saved(conversationId: String): Flow<String?> {
        val key = ComposerDraftKeys.keyFor(conversationId) ?: return flowOf(null)
        return shell.state.mapNotNull { it.snapshot }.map { it.entries[key].draftText() }.distinctUntilChanged()
    }

    override suspend fun save(conversationId: String, text: String): ShellStateEditOutcome {
        if (text.isBlank()) return clear(conversationId)
        val key = ComposerDraftKeys.keyFor(conversationId) ?: return ShellStateEditOutcome.REFUSED
        val value = ComposerDraftKeys.fitted(text)
        return proposeSettled { state -> draftSaveEdits(state.entries, key, value) }
    }

    override suspend fun clear(conversationId: String): ShellStateEditOutcome {
        val key = ComposerDraftKeys.keyFor(conversationId) ?: return ShellStateEditOutcome.REFUSED
        return proposeSettled { state -> draftClearEdits(state, key) }
    }

    /** Proposes what [edits] makes of the shown state, and once more after a conflict (which re-read the document). */
    private suspend fun proposeSettled(edits: (ShellStateState) -> List<SharedShellState.Edit>): ShellStateEditOutcome {
        val first = proposeOnce(edits)
        return if (first == ShellStateEditOutcome.CONFLICT) proposeOnce(edits) else first
    }

    private suspend fun proposeOnce(edits: (ShellStateState) -> List<SharedShellState.Edit>): ShellStateEditOutcome {
        val proposal = edits(shell.state.value)
        return if (proposal.isEmpty()) ShellStateEditOutcome.APPLIED else shell.propose(proposal)
    }
}

/**
 * The edits that record [value] as [key]'s draft over [entries]: none when it is already there, else the write plus
 * the removal of the least recently written other drafts beyond [ComposerDraftKeys.MAX_SAVED_DRAFTS].
 */
internal fun draftSaveEdits(entries: Map<String, ShellStateEntry>, key: String, value: String): List<SharedShellState.Edit> {
    if (entries[key].draftText() == value) return emptyList()
    val write = SharedShellState.Edit(key, JsonPrimitive(value))
    return listOf(write) + draftEvictions(entries, key).map { SharedShellState.Edit(it, null) }
}

/**
 * The removal of [key]'s draft. Skipped only when the shown document is live on this connection and has no such
 * draft; a document not yet read could still hold one, so the removal is sent (removing nothing is accepted).
 */
internal fun draftClearEdits(state: ShellStateState, key: String): List<SharedShellState.Edit> {
    val knownAbsent = state.editable && key !in state.entries
    return if (knownAbsent) emptyList() else listOf(SharedShellState.Edit(key, null))
}

/** The other drafts to remove so that, with [key], the document holds at most [ComposerDraftKeys.MAX_SAVED_DRAFTS]. */
private fun draftEvictions(entries: Map<String, ShellStateEntry>, key: String): List<String> {
    val others = entries.filterKeys { it != key && ComposerDraftKeys.isDraftKey(it) }
    val excess = others.size + 1 - ComposerDraftKeys.MAX_SAVED_DRAFTS
    if (excess <= 0) return emptyList()
    return others.entries.sortedBy { it.value.updatedAtMs }.take(excess).map { it.key }
}

/** The draft an entry holds; a missing or wrongly typed value is no draft. */
private fun ShellStateEntry?.draftText(): String? =
    (this?.value as? JsonPrimitive)?.takeIf { it.isString }?.content
