package com.letta.mobile.data.chat.conversations

import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.storage.SecureSettingsStore
import kotlin.time.Instant

/** The shared last-read cursor for a conversation, persisted in the existing client settings store. */
class ConversationReadCursors(private val store: SecureSettingsStore, private val backend: String) {
    private val observed = mutableMapOf<ConversationId, Map<String, Long>>()

    /** Counts incoming items strictly beyond the last rendered read cursor, deduplicated by message identity. */
    fun unread(conversation: ConversationId, messages: List<UiMessage>): Int {
        val cursor = load(conversation)
        val incoming = messages.filter { it.isInboxItem() }.associate { it.readIdentity() to it.epochMillis() }
        val unread = (observed[conversation].orEmpty() + incoming).filter { (id, timestamp) ->
            timestamp > cursor.first || timestamp == cursor.first && id !in cursor.second
        }
        observed[conversation] = unread
        return unread.size
    }

    /** Advances only through messages actually projected for the open conversation; never moves backwards. */
    fun markRead(conversation: ConversationId, messages: List<UiMessage>) {
        val latest = messages.maxOfOrNull { it.epochMillis() } ?: return
        val previous = load(conversation)
        if (latest < previous.first) return
        val ids = messages.filter { it.epochMillis() == latest }.mapTo(mutableSetOf()) { it.readIdentity() }
        // A replay can replace a projected identity; retain all items already observed at this timestamp.
        ids += observed[conversation].orEmpty().filterValues { it == latest }.keys
        if (latest == previous.first) ids += previous.second
        store.putString(key(conversation), (listOf(latest.toString()) + ids.sorted()).joinToString("\n"))
    }

    private fun load(conversation: ConversationId): Pair<Long, Set<String>> {
        val lines = store.getString(key(conversation))?.lines().orEmpty()
        return (lines.firstOrNull()?.toLongOrNull() ?: Long.MIN_VALUE) to lines.drop(1).toSet()
    }

    private fun key(conversation: ConversationId): String = "conversations.lastRead.$backend.${conversation.value}"

    private fun UiMessage.epochMillis(): Long = runCatching { Instant.parse(timestamp).toEpochMilliseconds() }.getOrDefault(0)

    private fun UiMessage.readIdentity(): String =
        agentMessageProvenance?.msgId?.takeIf(String::isNotBlank) ?: clientMessageId?.takeIf(String::isNotBlank) ?: id

    private fun UiMessage.isInboxItem(): Boolean =
        role == "user" && agentMessageProvenance != null
}
