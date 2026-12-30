package ca.oculair.baken.data.node.carrier.turn

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.holderWireId
import ca.oculair.baken.data.node.carrier.malformedRecords
import ca.oculair.baken.data.node.carrier.readHolderPayload
import ca.oculair.baken.data.node.carrier.validHolderReason
import ca.oculair.baken.data.node.carrier.writeHolderPayload


internal enum class HolderRecordPlacement {
    Current, Unknown, Stale;

    fun refusal(): HolderImport? = when (this) {
        Current -> null
        Unknown -> HolderImport.Unavailable
        Stale -> HolderImport.Rejected(0, RecordRefusal.STALE)
    }
}

internal const val HOLDER_RECORD_BATCH_COUNT = 32
private const val BATCH_BYTES = 262_144

internal class HolderRecordExchange(private val read: suspend () -> String?, private val write: suspend (String) -> Unit) {
    suspend fun notice(key: HolderRecordKey, id: String): HolderImport {
        write("notice\n$id\n${key.agent}\n${key.conversation}\n${key.epoch}")
        return readImport(read())
    }

    suspend fun exchange(key: HolderRecordKey, next: (Long) -> List<HolderRecord>): HolderImport {
        write("${key.agent}\n${key.conversation}\n${key.epoch}")
        val initial = readImport(read())
        if (initial !is HolderImport.Committed) return initial
        val batch = encodeRecordBatch(next(initial.watermark))
        write(batch.size.toString())
        for (payload in batch) writeHolderPayload(payload, write)
        return readImport(read())
    }
}

internal suspend fun serveHolderRecords(
    read: suspend () -> String?, write: suspend (String) -> Unit, sink: HolderRecordSink,
    holder: NoticeHolder = NoticeHolder("device"),
    placement: suspend (HolderRecordKey) -> HolderRecordPlacement,
) {
    while (true) {
        val text = read() ?: return
        if (text.startsWith("notice\n")) {
            write(encodeImport(sink.saveNotice(text, holder, placement)))
            continue
        }
        val key = decodeRecordKey(text)
        val refusal = placement(key).refusal()
        if (refusal != null) {
            write(encodeImport(refusal))
        } else {
            val watermark = sink.watermark(key)
            write(encodeImport(HolderImport.Committed(watermark)))
            val records = readRecordBatch(read)
            val result = placement(key).refusal() ?: importRecords(sink, key, watermark, records)
            write(encodeImport(result))
        }
    }
}

private fun encodeRecordBatch(records: List<HolderRecord>): List<String> {
    val batch = mutableListOf<String>()
    var remaining = BATCH_BYTES
    for (record in records.take(HOLDER_RECORD_BATCH_COUNT)) {
        val payload = encodeRecord(record)
        val size = payload.encodeToByteArray().size
        if (batch.isNotEmpty() && size > remaining) break
        batch.add(payload)
        remaining -= size
    }
    return batch
}

private suspend fun readRecordBatch(read: suspend () -> String?): List<HolderRecord> {
    val count = read()?.toIntOrNull()?.takeIf { it in 0..HOLDER_RECORD_BATCH_COUNT } ?: malformedRecords()
    var remaining = BATCH_BYTES
    return List(count) {
        val payload = readHolderPayload(read) ?: malformedRecords()
        remaining -= payload.encodeToByteArray().size
        if (count > 1 && remaining < 0) malformedRecords()
        decodeRecord(payload)
    }
}

private fun importRecords(sink: HolderRecordSink, key: HolderRecordKey, watermark: Long, records: List<HolderRecord>) =
    if (records.isEmpty()) HolderImport.Committed(watermark) else sink.import(key, records)

private fun decodeRecordKey(text: String): HolderRecordKey {
    val parts = text.split('\n', limit = 3)
    if (parts.size != 3 || !parts.take(2).all(holderWireId::matches)) malformedRecords()
    val epoch = parts[2].toULongOrNull() ?: malformedRecords()
    return HolderRecordKey(AgentId(parts[0]), ConversationId(parts[1]), epoch)
}

private fun encodeRecord(record: HolderRecord): String = when (record) {
    is HolderRecord.Delta -> "delta\n${record.seq}\n${record.turn}\n${record.json}"
    is HolderRecord.Closed -> "closed\n${record.seq}\n${record.turn}\n${record.terminalObserved}"
}

private fun decodeRecord(text: String): HolderRecord {
    val parts = text.split('\n', limit = 4)
    if (parts.size != 4 || !holderWireId.matches(parts[2])) malformedRecords()
    val seq = parts[1].toLongOrNull()?.takeIf { it > 0 } ?: malformedRecords()
    val turn = RequestId(parts[2])
    return when (parts[0]) {
        "delta" -> HolderRecord.Delta(seq, turn, parts[3])
        "closed" -> HolderRecord.Closed(seq, turn, parts[3].toBooleanStrictOrNull() ?: malformedRecords())
        else -> malformedRecords()
    }
}

private fun encodeImport(result: HolderImport): String = when (result) {
    is HolderImport.Committed -> "committed\n${result.watermark}"
    is HolderImport.Gap -> "gap\n${result.expected}"
    is HolderImport.Rejected -> "rejected\n${result.seq}\n${result.reason}"
    HolderImport.Unavailable -> "unavailable"
}

private fun readImport(text: String?): HolderImport {
    if (text == "unavailable") return HolderImport.Unavailable
    val parts = text?.split('\n', limit = 3) ?: malformedRecords()
    val seq = parts.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0 } ?: malformedRecords()
    return decodeImport(parts, seq)
}

private fun decodeImport(parts: List<String>, seq: Long): HolderImport =
    when (parts[0]) {
        "committed" -> if (parts.size == 2) HolderImport.Committed(seq) else malformedRecords()
        "gap" -> if (parts.size == 2 && seq > 0) HolderImport.Gap(seq) else malformedRecords()
        "rejected" -> {
            val reason = parts.getOrNull(2)?.takeIf(::validHolderReason) ?: malformedRecords()
            HolderImport.Rejected(seq, RecordRefusal.decode(reason))
        }
        else -> malformedRecords()
    }

internal fun classifyHolderPlacement(
    epoch: ULong?, requested: ULong, peer: String, claimant: String?, acceptsRecords: Boolean,
): HolderRecordPlacement = when {
    epoch == null || epoch < requested -> HolderRecordPlacement.Unknown
    epoch > requested -> HolderRecordPlacement.Stale
    claimant != null && claimant != peer -> HolderRecordPlacement.Stale
    claimant == peer && acceptsRecords -> HolderRecordPlacement.Current
    else -> HolderRecordPlacement.Unknown
}

internal class NoticeHolder(
    val peer: String,
    val name: String = peer.take(12),
    val authorized: (HolderRecordKey) -> Boolean = { false },
)

private suspend fun HolderRecordSink.saveNotice(
    text: String, holder: NoticeHolder, placement: suspend (HolderRecordKey) -> HolderRecordPlacement,
): HolderImport {
    val fields = text.split('\n', limit = 3)
    if (fields.size != 3) malformedRecords()
    if (!Regex("[a-f0-9]{64}").matches(fields[1])) malformedRecords()
    val key = decodeRecordKey(fields[2])
    val refusal = placement(key).refusal()
    if (!holder.authorized(key)) return refusal ?: HolderImport.Rejected(0, RecordRefusal.FOREIGN)
    return if (notice(key, holder.peer, holder.name)) HolderImport.Committed(0) else HolderImport.Unavailable
}
