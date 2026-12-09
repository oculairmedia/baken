package com.letta.mobile.data.shellstate.drafts

import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.shellstate.HostComposerDrafts
import com.letta.mobile.data.shellstate.ShellStateEditOutcome
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * A host's draft store in memory: [held] is what the host keeps, [writes] every write in the order it landed. Each
 * write takes [latencyMs] of virtual time, as a round trip would. [held] is null until the document is "read".
 */
internal class RecordingComposerDrafts(
    initial: Map<String, String>? = emptyMap(),
    private val latencyMs: Long = 0L,
) : HostComposerDrafts {
    val held = MutableStateFlow(initial)
    val writes = mutableListOf<String>()

    fun valueOf(conversationId: String): String? = held.value?.get(conversationId)

    override fun saved(conversationId: ConversationId): Flow<String?> =
        held.filterNotNull().map { it[conversationId.value] }

    override suspend fun save(conversationId: ConversationId, text: String): ShellStateEditOutcome {
        delay(latencyMs)
        writes += "save $conversationId $text"
        held.update { current ->
            val entries = current.orEmpty()
            if (text.isBlank()) entries - conversationId.value else entries + (conversationId.value to text)
        }
        return ShellStateEditOutcome.APPLIED
    }

    override suspend fun clear(conversationId: ConversationId): ShellStateEditOutcome {
        delay(latencyMs)
        writes += "clear $conversationId"
        held.update { current -> current.orEmpty() - conversationId.value }
        return ShellStateEditOutcome.APPLIED
    }
}
