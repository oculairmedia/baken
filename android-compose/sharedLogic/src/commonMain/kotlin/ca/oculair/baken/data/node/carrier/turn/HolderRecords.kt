package ca.oculair.baken.data.node.carrier.turn

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId

/**
 * What the device that holds an agent recorded for one conversation while it held it (holder-records v1).
 *
 * The holder writes a record durably before it sends it. The server imports records in order into its own conversation
 * feed and answers with its watermark; clients only ever read the server's feed. [HolderRecord.seq] starts at 1 for each
 * [HolderRecordKey] and has no gaps. It is not a feed position: the server gives an imported record its own.
 * [epoch] is the placement epoch, so a later stay on the same device starts a new sequence.
 */
internal data class HolderRecordKey(val agent: AgentId, val conversation: ConversationId, val epoch: ULong)

/** One record of turn [turn]; the holder mints the id of a turn that nobody asked for. */
internal sealed interface HolderRecord {
    val seq: Long
    val turn: RequestId

    /** A relayed `stream_delta` body in the shape that the server's own feed stores. */
    data class Delta(override val seq: Long, override val turn: RequestId, val json: String) : HolderRecord

    /** The turn ended; [terminalObserved] is false when the runtime was lost before it reported an end. */
    data class Closed(override val seq: Long, override val turn: RequestId, val terminalObserved: Boolean) : HolderRecord
}

/** The holder's durable records. Nothing is dropped before [acknowledged] covers it. */
internal interface HolderRecordSource {
    /** Stores the next delta of [turn] and returns it once it is durable. */
    fun append(key: HolderRecordKey, turn: RequestId, json: String): HolderRecord

    /** Stores the end of [turn]; closing it again returns the first end. */
    fun close(key: HolderRecordKey, turn: RequestId, terminalObserved: Boolean): HolderRecord

    /** Up to [limit] records after [seq], in order. */
    fun after(key: HolderRecordKey, seq: Long, limit: Int): List<HolderRecord>

    /** The server holds everything up to [seq]. */
    fun acknowledged(key: HolderRecordKey, seq: Long)
}

/** The server's answer to a batch. Only [Committed] lets the holder forget anything. */
internal sealed interface HolderImport {
    /** Everything up to [watermark] is durable in the server's feed; repeated records change nothing. */
    data class Committed(val watermark: Long) : HolderImport

    /** The batch started later than [expected]; nothing of it was imported. */
    data class Gap(val expected: Long) : HolderImport

    /** The record at [seq] can never be imported, for a fixed [reason]; the ones before it are durable. */
    data class Rejected(val seq: Long, val reason: RecordRefusal) : HolderImport

    /** The server could not store it now; the holder sends it again. */
    data object Unavailable : HolderImport
}

/** The checked way into the server's conversation feed for records of another device. */
internal interface HolderRecordSink {
    fun notice(key: HolderRecordKey, peer: String, device: String): Boolean = false
    fun import(key: HolderRecordKey, records: List<HolderRecord>): HolderImport

    /** The last imported sequence, 0 for a key it has never seen. */
    fun watermark(key: HolderRecordKey): Long
}

internal enum class RecordRefusal {
    BAD_DELTA, FOREIGN, BAD_SEQUENCE, BAD_BATCH, STALE, UNKNOWN;

    companion object {
        fun decode(code: String) = entries.firstOrNull { it.name == code } ?: UNKNOWN
    }
}
