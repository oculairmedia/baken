package com.letta.mobile.data.mailbox.storage

import com.letta.mobile.data.mailbox.MailItem
import com.letta.mobile.data.mailbox.AgentMailboxStore
import com.letta.mobile.data.mailbox.MailboxInboundMessage
import com.letta.mobile.data.controller.node.iroh.AtomicJsonFile
import com.letta.mobile.data.serialization.LettaJson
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
        return save(items + message.asItem(nextSequence(items), original.threadId, replyTo))
    }

    override fun list(agentId: String, folder: String, beforeSeq: Long?, limit: Int): List<MailItem> {
        require(limit in 1..100)
        require(folder in FOLDERS)
        return AtomicJsonFile.withProcessLock(file.toPath()) {
            val items = read().items
            items.asSequence()
                .filter { item ->
                    when (folder) {
                        "inbox" -> item.toAgentId == agentId
                        "sent" -> item.fromAgentId == agentId
                        else -> item.fromAgentId == agentId && currentReplyMissing(item, items)
                    }
                }
                .filter { beforeSeq == null || it.seq < beforeSeq }
                .sortedByDescending { it.seq }
                .take(limit)
                .toList()
        }
    }

    override fun read(agentId: String, msgId: String, fromAgentId: String): MailItem? = AtomicJsonFile.withProcessLock(file.toPath()) {
        read().items.firstOrNull {
            it.msgId == msgId && it.fromAgentId == fromAgentId && (it.fromAgentId == agentId || it.toAgentId == agentId)
        }
    }

    override fun recipientOf(msgId: String, fromAgentId: String): String? = AtomicJsonFile.withProcessLock(file.toPath()) {
        read().items.singleOrNull { it.msgId == msgId && it.fromAgentId == fromAgentId }?.toAgentId
    }

    override fun claim(
        agentId: String,
        msgId: String,
        fromAgentId: String,
        handlingConversationId: String,
    ): Boolean = AtomicJsonFile.withProcessLock(file.toPath()) {
        val current = read()
        val index = current.items.indexOfFirst { it.msgId == msgId && it.fromAgentId == fromAgentId && it.toAgentId == agentId }
        if (index < 0) return@withProcessLock false
        val item = current.items[index]
        when {
            item.handlingConversationId == null -> save(current.items.toMutableList().also {
                it[index] = item.copy(state = "claimed", handlingConversationId = handlingConversationId)
            })
            item.handlingConversationId == handlingConversationId -> true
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

private fun MailboxInboundMessage.asItem(
    seq: Long,
    threadId: String = this.threadId ?: msgId,
    replyTo: String? = this.replyTo,
): MailItem = MailItem(seq, msgId, threadId, fromAgentId, toAgentId, body, ts, "delivered", replyTo = replyTo)
