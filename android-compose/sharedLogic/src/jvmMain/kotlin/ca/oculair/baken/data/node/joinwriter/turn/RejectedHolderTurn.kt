package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import java.nio.file.Path
import java.util.UUID
import java.util.logging.Logger

/** Archive before replacing undeliverable suffix slots with idempotent, interrupted closures. */
internal fun HolderRecordState.archiveRejectedTurn(
    file: Path, key: HolderRecordKey, seq: Long,
): Map<Long, HolderRecord.Closed>? {
    val rejected = records.firstOrNull { it.seq == seq } as? HolderRecord.Delta ?: return null
    if (rejected.turn in open) return null
    val suffix = records.filter { it.turn == rejected.turn && it.seq >= seq }
    suffix.archive(file, key)
    return suffix.associate { it.seq to HolderRecord.Closed(it.seq, it.turn, false) }
}

internal fun List<HolderRecord>.archive(file: Path, key: HolderRecordKey) {
    val archive = file.resolveSibling("${file.fileName}.rejected-${UUID.randomUUID()}")
    val text = joinToString("") { it.row(key).line().decodeToString() }
    AtomicJsonFile.write(archive, text, requireAtomic = true)
    Logger.getLogger("JoinedHolderRecords").warning("Rejected holder history retained in ${archive.fileName}")
}
