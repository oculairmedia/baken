package com.letta.mobile.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Attachment row for [PendingLocalEntity].
 *
 * letta-mobile-e0m5a: previously image bytes were inlined as base64 inside
 * `pending_local_messages.attachmentsJson`. That row shape silently
 * exceeded the 2 MiB CursorWindow on conversations with two or more large
 * attachments and tripped OOM on the hydrate path. The new shape keeps
 * the row metadata cheap (zero blob, ~tens of bytes) and lets the consumer
 * load each BLOB exactly once, on demand.
 *
 * - `otid` is the parent message key. CASCADE delete keeps the two tables
 *   in lockstep.
 * - `position` preserves render order in the chat bubble.
 * - `sha256` is the content-addressed key the bubble layer can use to
 *   dedupe and to address the BLOB externally if we move to file storage.
 * - `byteLength` is the projected payload size — the row itself stores
 *   nothing of that size; only the `blob` column carries it.
 */
@Entity(
    tableName = "pending_local_attachments",
    primaryKeys = ["otid", "position"],
    indices = [
        Index(value = ["sha256"]),
        Index(value = ["otid"]),
    ],
    foreignKeys = [
        ForeignKey(
            entity = PendingLocalEntity::class,
            parentColumns = ["otid"],
            childColumns = ["otid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class PendingLocalAttachmentEntity(
    val otid: String,
    val position: Int,
    val sha256: String,
    val mediaType: String,
    val byteLength: Long,
    val blob: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PendingLocalAttachmentEntity) return false
        return otid == other.otid &&
            position == other.position &&
            sha256 == other.sha256 &&
            mediaType == other.mediaType &&
            byteLength == other.byteLength &&
            blob.contentEquals(other.blob)
    }

    override fun hashCode(): Int {
        var result = otid.hashCode()
        result = 31 * result + position
        result = 31 * result + sha256.hashCode()
        result = 31 * result + mediaType.hashCode()
        result = 31 * result + byteLength.hashCode()
        result = 31 * result + blob.contentHashCode()
        return result
    }
}
