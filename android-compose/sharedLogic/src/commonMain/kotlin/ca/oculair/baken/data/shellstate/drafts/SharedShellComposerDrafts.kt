package ca.oculair.baken.data.shellstate.drafts

import ca.oculair.baken.data.shellstate.ComposerDraftConversation
import ca.oculair.baken.data.shellstate.ComposerDraftKeys
import ca.oculair.baken.data.shellstate.HostComposerDrafts
import ca.oculair.baken.data.shellstate.ShellStateEditOutcome
import ca.oculair.baken.data.shellstate.ShellStateEntry
import ca.oculair.baken.data.shellstate.shared.SharedShellState
import ca.oculair.baken.data.shellstate.shared.ShellStateState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.jvm.JvmInline

/**
 * [HostComposerDrafts] over the shared shell state client ([SharedShellState]), the same one every other area uses.
 * The owner of [shell] runs it ([SharedShellState.run]); this class only reads its document and proposes edits.
 *
 * A save that would take the document past [ComposerDraftKeys.MAX_SAVED_DRAFTS] drafts removes the least recently
 * written other drafts in the same proposal, so the host takes both or neither. A write that conflicts with another
 * device's write of the same draft is proposed once more on the document the conflict re-read; a save or a clear that
 * would change nothing is not sent at all.
 */
internal class SharedShellComposerDrafts(private val shell: SharedShellState) : HostComposerDrafts {
    override fun saved(conversation: ComposerDraftConversation): Flow<String?> {
        val key = DraftEntryKey.of(conversation) ?: return flowOf(null)
        return shell.state.mapNotNull { it.snapshot }.map { key.textIn(it.entries) }.distinctUntilChanged()
    }

    override suspend fun save(conversation: ComposerDraftConversation, text: String): ShellStateEditOutcome {
        if (text.isBlank()) return clear(conversation)
        val key = DraftEntryKey.of(conversation) ?: return ShellStateEditOutcome.REFUSED
        val draft = FittedDraft(ComposerDraftKeys.fitted(text))
        return proposeSettled { state -> key.saveEdits(state.entries, draft) }
    }

    override suspend fun clear(conversation: ComposerDraftConversation): ShellStateEditOutcome {
        val key = DraftEntryKey.of(conversation) ?: return ShellStateEditOutcome.REFUSED
        return proposeSettled { state -> key.clearEdits(state) }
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

/** The draft text as it is written: already cut to fit by [ComposerDraftKeys.fitted]. */
@JvmInline
private value class FittedDraft(val text: String)

/** One conversation's draft entry key in the shell state document, as [ComposerDraftKeys.keyFor] forms it. */
@JvmInline
private value class DraftEntryKey(val raw: String) {
    /** The draft this key holds in [entries]; a missing or wrongly typed value is no draft. */
    fun textIn(entries: Map<String, ShellStateEntry>): String? =
        (entries[raw]?.value as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * The edits that record [draft] under this key over [entries]: none when it is already there, else the write plus
     * the removal of the least recently written other drafts beyond [ComposerDraftKeys.MAX_SAVED_DRAFTS].
     */
    fun saveEdits(entries: Map<String, ShellStateEntry>, draft: FittedDraft): List<SharedShellState.Edit> {
        if (textIn(entries) == draft.text) return emptyList()
        val write = SharedShellState.Edit(raw, JsonPrimitive(draft.text))
        return listOf(write) + evictionsIn(entries).map { SharedShellState.Edit(it, null) }
    }

    /**
     * The removal of this key's draft. Skipped only when the shown document is live on this connection and has no
     * such draft; a document not yet read could still hold one, so the removal is sent (removing nothing is accepted).
     */
    fun clearEdits(state: ShellStateState): List<SharedShellState.Edit> {
        val knownAbsent = state.editable && raw !in state.entries
        return if (knownAbsent) emptyList() else listOf(SharedShellState.Edit(raw, null))
    }

    /** The other drafts to remove so that, with this one, [entries] hold at most [ComposerDraftKeys.MAX_SAVED_DRAFTS]. */
    private fun evictionsIn(entries: Map<String, ShellStateEntry>): List<String> {
        val others = entries.filterKeys { it != raw && ComposerDraftKeys.isDraftKey(it) }
        val excess = others.size + 1 - ComposerDraftKeys.MAX_SAVED_DRAFTS
        if (excess <= 0) return emptyList()
        return others.entries.sortedBy { it.value.updatedAtMs }.take(excess).map { it.key }
    }

    companion object {
        /** [conversation]'s draft key, or null when the id cannot form one (see [ComposerDraftKeys.keyFor]). */
        fun of(conversation: ComposerDraftConversation): DraftEntryKey? =
            ComposerDraftKeys.keyFor(conversation)?.let(::DraftEntryKey)
    }
}
