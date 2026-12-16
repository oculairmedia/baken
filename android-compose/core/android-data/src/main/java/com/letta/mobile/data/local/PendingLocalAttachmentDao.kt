package com.letta.mobile.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

/**
 * Attachment DAO for [PendingLocalEntity].
 *
 * letta-mobile-e0m5a: bubbles hydrate one BLOB at a time via [blobFor], not
 * by joining the blob column on the conversation list query. The list
 * shape — [metadatasFor] — projects zero BLOB columns so it stays inside
 * the CursorWindow even with hundreds of pending local messages.
 */
@Dao
interface PendingLocalAttachmentDao {
    /**
     * Insert or replace the attachment rows for one [PendingLocalEntity].
     * Replaces any prior rows for the same `otid` so updates to the
     * parent message atomically swap its attachments.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<PendingLocalAttachmentEntity>)

    /**
     * Drop the prior attachments for [otid] without affecting the parent
     * row. Called from the store's transactional save path before
     * [insertAll].
     */
    @Query("DELETE FROM pending_local_attachments WHERE otid = :otid")
    suspend fun deleteForOtid(otid: String)

    /**
     * Metadata-only projection: ordered by [PendingLocalAttachmentEntity.position],
     * zero BLOB columns. Safe to call for every conversation in a list.
     */
    @Query(
        """
        SELECT position, sha256, mediaType, byteLength
        FROM pending_local_attachments
        WHERE otid = :otid
        ORDER BY position ASC
        """,
    )
    suspend fun metadatasFor(otid: String): List<PendingLocalAttachmentMeta>

    /**
     * Single BLOB accessor — lazy load one attachment's bytes at a time.
     * Returns null if no row matches.
     */
    @Query(
        "SELECT substr(blob, :start, 262144) FROM pending_local_attachments WHERE otid = :otid AND position = :position",
    )
    suspend fun blobSlice(otid: String, position: Int, start: Int): ByteArray?

    @Transaction
    suspend fun blobFor(otid: String, position: Int): ByteArray? =
        readPayloadBytes { start -> blobSlice(otid, position, start) }

    /**
     * Transactional helper: drop-then-insert attachments for [otid]. Used
     * by the store so a parent row never references a missing attachment.
     */
    @Transaction
    suspend fun replaceForOtid(otid: String, rows: List<PendingLocalAttachmentEntity>) {
        deleteForOtid(otid)
        insertAll(rows)
    }
}

/**
 * Metadata projection for a single attachment row — never carries the BLOB.
 */
data class PendingLocalAttachmentMeta(
    val position: Int,
    val sha256: String,
    val mediaType: String,
    val byteLength: Long,
)
