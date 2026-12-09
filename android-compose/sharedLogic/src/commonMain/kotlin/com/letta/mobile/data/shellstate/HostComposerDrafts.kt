package com.letta.mobile.data.shellstate

import com.letta.mobile.data.model.ConversationId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * The person's unsent composer drafts, one per conversation, kept on the host in the shell state document
 * ([ComposerDraftKeys]) so a crash, a reload or another paired device brings the text back. The chat ports depend on
 * this port; the implementation over the shared shell state client (`SharedShellComposerDrafts`) is bound by the app.
 *
 * A write is a proposal to the host, refused while the host is out of reach or does not serve shell state
 * ([ShellStateEditOutcome]); nothing is queued, so the composer's own in-memory text stays the truth while typing and
 * the host copy is only what a restart restores.
 */
interface HostComposerDrafts {
    /**
     * [conversationId]'s saved draft as the host's document holds it, emitted once a document is known (the host's,
     * or this device's mirror of it until the host answers); null when there is none.
     */
    fun saved(conversationId: ConversationId): Flow<String?>

    /** Records [text] as [conversationId]'s draft; blank text removes it. */
    suspend fun save(conversationId: ConversationId, text: String): ShellStateEditOutcome

    /** Removes [conversationId]'s draft. */
    suspend fun clear(conversationId: ConversationId): ShellStateEditOutcome

    companion object {
        /** No host behind it (tests, previews): nothing is saved and every write is refused. */
        val None: HostComposerDrafts = object : HostComposerDrafts {
            override fun saved(conversationId: ConversationId): Flow<String?> = flowOf(null)
            override suspend fun save(conversationId: ConversationId, text: String) = ShellStateEditOutcome.OFFLINE
            override suspend fun clear(conversationId: ConversationId) = ShellStateEditOutcome.OFFLINE
        }
    }
}
