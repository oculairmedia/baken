package ca.oculair.baken.data.mailbox.storage

import ca.oculair.baken.data.mailbox.MailboxParticipant
import ca.oculair.baken.data.mailbox.MailboxMessageId
import ca.oculair.baken.data.mailbox.MailboxContextId
import ca.oculair.baken.data.mailbox.MailItem
import ca.oculair.baken.data.mailbox.AgentMailboxStore
import ca.oculair.baken.data.mailbox.MailboxInboundMessage
import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.serialization.LettaJson
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** File-backed host mailbox with atomic replacement and process locking. */
class FileAgentMailboxStore(directory: File) : AgentMailboxStore {
    private val file = File(directory, "agent-mailbox-v1.json")

    override fun store(message: MailboxInboundMessage): Boolean = AtomicJsonFile.withProcessLock(file.toPath()) {
        val current = read()
        val existing = current.items.firstOrNull { it.sameIdentity(message) }
        when {
            existing == null -> when {
                message.replyTo == null && message.threadId == null -> save(current.items + message.asItem(nextSequence(current.items)))
                message.replyTo != null -> storeReply(current.items, message)
                else -> false
            }
            existing.samePayload(message) -> true
            else -> false
        }
    }

    override fun matchesStored(message: MailboxInboundMessage): Boolean = AtomicJsonFile.withProcessLock(file.toPath()) {
        read().items.singleOrNull { it.sameIdentity(message) }?.samePayload(message) == true
    }

    override fun reply(message: MailboxInboundMessage, replyTo: String): Boolean = store(
        message.copy(replyTo = replyTo),
    )

    private fun storeReply(items: List<MailItem>, message: MailboxInboundMessage): Boolean {
        val replyTo = message.replyTo ?: return false
        val original = items.singleOrNull {
            it.msgId == replyTo && it.fromAgentId == message.toAgentId && it.toAgentId == message.fromAgentId
        } ?: return false
        if (message.threadId != null && message.threadId != original.threadId) return false
        return save(items + message.asItem(nextSequence(items), MailboxMessageId(original.threadId), replyTo))
    }

    override fun list(agentId: MailboxParticipant, folder: String, beforeSeq: Long?, limit: Int): List<MailItem> {
        require(limit in 1..100)
        require(folder in FOLDERS)
        return AtomicJsonFile.withProcessLock(file.toPath()) {
            val items = read().items
            items.asSequence()
                .filter { item ->
                    when (folder) {
                        "inbox" -> item.toAgentId == agentId.value
                        "sent" -> item.fromAgentId == agentId.value
                        else -> item.fromAgentId == agentId.value && currentReplyMissing(item, items)
                    }
                }
                .filter { beforeSeq == null || it.seq < beforeSeq }
                .sortedByDescending { it.seq }
                .take(limit)
                .toList()
        }
    }

    override fun read(
        agentId: MailboxParticipant,
        msgId: MailboxMessageId,
        fromAgentId: MailboxParticipant,
    ): MailItem? = AtomicJsonFile.withProcessLock(file.toPath()) {
        read().items.firstOrNull {
            it.matchesKey(msgId, fromAgentId) && (it.fromAgentId == agentId.value || it.toAgentId == agentId.value)
        }
    }

    override fun recipientOf(
        msgId: MailboxMessageId,
        fromAgentId: MailboxParticipant,
    ): String? = AtomicJsonFile.withProcessLock(file.toPath()) {
        read().items.singleOrNull { it.matchesKey(msgId, fromAgentId) }?.toAgentId
    }

    override fun claim(
        agentId: MailboxParticipant,
        msgId: MailboxMessageId,
        fromAgentId: MailboxParticipant,
        handlingConversationId: MailboxContextId,
    ): Boolean = AtomicJsonFile.withProcessLock(file.toPath()) {
        val current = read()
        val index = current.items.indexOfFirst { it.matchesKey(msgId, fromAgentId) && it.toAgentId == agentId.value }
        if (index < 0) return@withProcessLock false
        val item = current.items[index]
        when {
            item.handlingConversationId == null -> save(current.items.toMutableList().also {
                it[index] = item.copy(state = "claimed", handlingConversationId = handlingConversationId.value)
            })
            item.handlingConversationId == handlingConversationId.value -> true
            else -> false
        }
    }

    private fun currentReplyMissing(item: MailItem, items: List<MailItem>): Boolean =
        items.none { reply -> reply.replyTo == item.msgId && reply.fromAgentId == item.toAgentId && reply.toAgentId == item.fromAgentId }

    private fun MailItem.sameIdentity(message: MailboxInboundMessage): Boolean =
        fromAgentId == message.fromAgentId && toAgentId == message.toAgentId && msgId == message.msgId

    private fun MailItem.samePayload(message: MailboxInboundMessage): Boolean =
        body == message.body && ts == message.ts && replyTo == message.replyTo &&
            (message.threadId == null || threadId == message.threadId)

    private fun nextSequence(items: List<MailItem>): Long = (items.maxOfOrNull { it.seq } ?: 0L) + 1

    private fun save(items: List<MailItem>): Boolean {
        AtomicJsonFile.write(file.toPath(), LettaJson.persisted.encodeToString(Saved(items)))
        return true
    }

    private fun read(): Saved = AtomicJsonFile.readOrNull(file.toPath())?.let {
        LettaJson.persisted.decodeFromString(Saved.serializer(), it)
    } ?: Saved()

    @Serializable private data class Saved(val items: List<MailItem> = emptyList())
    private companion object { val FOLDERS = setOf("inbox", "sent", "awaiting") }
}

private fun MailItem.matchesKey(message: MailboxMessageId, sender: MailboxParticipant): Boolean =
    msgId == message.value && fromAgentId == sender.value

private fun MailboxInboundMessage.asItem(
    seq: Long,
    threadId: MailboxMessageId = MailboxMessageId(this.threadId ?: msgId),
    replyTo: String? = this.replyTo,
): MailItem = MailItem(seq, msgId, threadId.value, fromAgentId, toAgentId, body, ts, "delivered", replyTo = replyTo)
