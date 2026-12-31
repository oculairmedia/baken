package ca.oculair.baken.data.controller.node.iroh.feed


import ca.oculair.baken.data.controller.node.iroh.holder.HolderLifecycleTurn
import ca.oculair.baken.data.node.carrier.turn.RecordRefusal
import ca.oculair.baken.data.model.IdFormats
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import ca.oculair.baken.data.node.carrier.turn.HolderImport
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.runtime.admitsParentStreamDelta
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun applyHolderRecords(editor: FeedLogEditor, log: FeedLog, source: String, records: List<HolderRecord>,
): HolderImport {
    records.firstOrNull { it.seq <= 0 }?.let { return HolderImport.Rejected(it.seq, RecordRefusal.BAD_SEQUENCE) }
    var mark = log.holderMarks[source] ?: 0
    firstGap(records, mark)?.let { return it }
    for (record in records) {
        if (record.seq <= mark) continue
        if (!applyRecord(editor, log, record)) return HolderImport.Rejected(record.seq, RecordRefusal.BAD_DELTA)
        mark = record.seq
        log.holderMarks[source] = mark
    }
    return HolderImport.Committed(mark)
}

private fun firstGap(records: List<HolderRecord>, mark: Long): HolderImport.Gap? {
    var expected = mark
    for (record in records) {
        if (record.seq <= mark) continue
        if (record.seq - 1 != expected) return HolderImport.Gap(expected + 1)
        expected = record.seq
    }
    return null
}

private fun applyRecord(editor: FeedLogEditor, log: FeedLog, record: HolderRecord): Boolean {
    val turn = journalTurn(record.turn.value)
    return when (record) {
        is HolderRecord.Delta -> append(editor, log, turn, record.json)
        is HolderRecord.Closed -> {
            if (log.turns[turn]?.closed != true) {
                open(editor, log, turn)
                editor.close(log, turn, TurnEnd(record.terminalObserved))
            }
            log.holderTurns.remove(turn)
            true
        }
    }
}

private fun append(editor: FeedLogEditor, log: FeedLog, turn: JournalTurn, raw: String): Boolean {
    val scope = AppServerRuntimeScope(log.key.agentId.value, log.key.conversationId.value)
    val delta = decode(raw)?.takeIf { admitsParentStreamDelta(it, scope) } ?: return false
    if (log.hasEcho(delta, turn)) return true
    if (log.turns[turn]?.closed == true) return false
    open(editor, log, turn)
    editor.append(log, turn, delta)
    return true
}

private fun open(editor: FeedLogEditor, log: FeedLog, turn: JournalTurn) {
    if (log.turns[turn]?.opened != true) editor.open(log, turn)
    log.holderTurns.add(turn)
}

private fun decode(raw: String): JsonObject? = try {
    Json.parseToJsonElement(raw) as? JsonObject
} catch (_: IllegalArgumentException) {
    null
}

internal fun FeedLog.hasEcho(delta: JsonObject, turn: JournalTurn): Boolean {
    val id = echoId(delta, turn) ?: return false
    return id in echoIds || fallbackEchoIds?.containsKey(id) == true
}

internal fun echoId(delta: JsonObject, turn: JournalTurn): String? {
    if (delta.text("message_type") != "user_message") return null
    return delta.text("client_message_id") ?: delta.text("otid") ?: turn.value
}

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

internal fun FeedLog.openHolderTurns(): List<HolderLifecycleTurn> =
    holderTurns.map { turn ->
            val echo = entries.firstOrNull { it.turn == turn && it.isUserEcho }?.payload
            HolderLifecycleTurn(turn.value, echo?.let { echoId(it, turn) } ?: turn.value)
        }

internal fun FeedLog.rejectStale(epoch: ULong, records: List<HolderRecord>): HolderImport.Rejected? {
    val newest = newestHolderEpoch() ?: return null
    if (epoch >= newest) return null
    return HolderImport.Rejected(records.firstOrNull()?.seq ?: 0, RecordRefusal.STALE)
}

internal fun JournalKey.noticeTurn(peer: String): JournalTurn {
    val identity = "${agentId.value}:${conversationId.value}:$peer"
    return journalTurn("notice-${java.util.UUID.nameUUIDFromBytes(identity.encodeToByteArray())}")
}

internal fun JournalKey.previousNotices(key: HolderRecordKey, peer: String): Set<JournalTurn> {
    val legacy = JournalKey(key.agent, key.conversation)
    val alias = JournalKey(agentId, ConversationId(IdFormats.defaultConversationIdFor(agentId.value)))
    val spellings = if (conversationId.value == IdFormats.DEFAULT_CONVERSATION_ID) setOf(this, legacy, alias) else setOf(this, legacy)
    return spellings.mapTo(mutableSetOf()) { it.noticeTurn(peer) }
}
