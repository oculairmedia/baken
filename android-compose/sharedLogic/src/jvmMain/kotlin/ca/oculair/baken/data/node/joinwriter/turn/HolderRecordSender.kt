package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.node.carrier.turn.HOLDER_RECORD_BATCH_COUNT
import ca.oculair.baken.data.node.carrier.turn.RecordRefusal
import ca.oculair.baken.data.node.carrier.turn.HolderImport
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import java.util.logging.Logger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

private const val FIRST_RETRY = 250L
private const val MAX_RETRY = 8_000L
private val recordLog = Logger.getLogger("JoinedHolderRecords")

internal suspend fun sendPendingHolderRecords(
    source: DiskHolderRecords,
    notice: suspend (HolderRecordKey, String) -> HolderImport = { _, _ -> HolderImport.Unavailable },
    exchange: suspend (HolderRecordKey, (Long) -> List<HolderRecord>) -> HolderImport,
) {
    var delayMs = FIRST_RETRY
    while (true) {
        try {
            pumpRecords(source, notice, exchange)
        } catch (failure: LocalRecordFailure) {
            if (delayMs == FIRST_RETRY) recordLog.warning("Cannot save holder history. Check free space: ${failure.cause}")
            kotlinx.coroutines.delay(delayMs)
            delayMs = (delayMs * 2).coerceAtMost(MAX_RETRY)
        }
    }
}

private class LocalRecordFailure(cause: java.io.IOException) : RuntimeException(cause)

private inline fun <T> localRecordWrite(action: () -> T): T = try {
    action()
} catch (failure: java.io.IOException) {
    throw LocalRecordFailure(failure)
}

private suspend fun pumpRecords(
    source: DiskHolderRecords,
    notice: suspend (HolderRecordKey, String) -> HolderImport = { _, _ -> HolderImport.Unavailable },
    exchange: suspend (HolderRecordKey, (Long) -> List<HolderRecord>) -> HolderImport,
) {
    val cursors = mutableMapOf<HolderRecordKey, Long>()
    var backoff = FIRST_RETRY
    while (true) {
        val revision = source.revision.value
        val keys = localRecordWrite { source.pendingKeys() }
        cursors.keys.retainAll(keys.toSet())
        var progressed = false
        for (key in keys) {
            deliverHolderBatch(source, key, cursors, exchange)
            progressed = progressed || source.revision.value != revision
        }
        val notices = source.notices
        for ((key, item) in notices) {
            val result = notice(key, item.first)
            source.applyNotice(key, item.second, result)
        }
        backoff = when {
            progressed -> FIRST_RETRY
            keys.isEmpty() && notices.isEmpty() -> {
                source.revision.first { it != revision }
                FIRST_RETRY
            }
            else -> {
                withTimeoutOrNull(backoff) { source.revision.first { it != revision } }
                (backoff * 2).coerceAtMost(MAX_RETRY)
            }
        }
    }
}

private fun DiskHolderRecords.applyNotice(key: HolderRecordKey, seq: Long, result: HolderImport) {
    if (result == HolderImport.Unavailable) retrying.add(key) else retrying.remove(key)
    if (result is HolderImport.Committed) localRecordWrite { confirmed(key, seq) }
}

private suspend fun deliverHolderBatch(
    source: DiskHolderRecords,
    key: HolderRecordKey,
    cursors: MutableMap<HolderRecordKey, Long>,
    exchange: suspend (HolderRecordKey, (Long) -> List<HolderRecord>) -> HolderImport,
) {
    val result = exchange(key) { watermark -> source.after(key, cursors[key] ?: watermark, HOLDER_RECORD_BATCH_COUNT) }
    localRecordWrite { when (result) {
        is HolderImport.Committed -> {
            if (!source.acceptCommit(key, result.watermark)) refuseKey(source, key)
            cursors.remove(key)
        }
        is HolderImport.Gap -> {
            cursors[key] = result.expected - 1
            source.retryOrRefuse(key)
        }
        is HolderImport.Rejected -> {
            cursors.remove(key)
            if (result.reason == RecordRefusal.BAD_DELTA) source.quarantine(key, result.seq)
            else source.retryOrRefuse(key)
        }
        HolderImport.Unavailable -> Unit // Storage outage, not a refusal.
    } }
}

private fun refuseKey(source: DiskHolderRecords, key: HolderRecordKey) {
    if (source.refuse(key)) recordLog.warning("Joined holder record key rejected")
}
