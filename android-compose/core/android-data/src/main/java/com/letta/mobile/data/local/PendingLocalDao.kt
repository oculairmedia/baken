package com.letta.mobile.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface PendingLocalDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: PendingLocalEntity)

    @Query("SELECT otid, conversationId, '' AS content, '' AS attachmentsJson, sentAtEpochMs FROM pending_local_messages WHERE conversationId = :conversationId ORDER BY sentAtEpochMs ASC")
    suspend fun listMetadata(conversationId: String): List<PendingLocalEntity>

    @Query("SELECT substr(CAST(content AS BLOB), :start, 262144) FROM pending_local_messages WHERE otid = :otid")
    suspend fun contentSlice(otid: String, start: Int): ByteArray?

    @Query("SELECT substr(CAST(attachmentsJson AS BLOB), :start, 262144) FROM pending_local_messages WHERE otid = :otid")
    suspend fun attachmentsSlice(otid: String, start: Int): ByteArray?

    @androidx.room.Transaction
    suspend fun listForConversation(conversationId: String): List<PendingLocalEntity> =
        listMetadata(conversationId).map { row ->
            row.copy(
                content = checkNotNull(readPayloadBytes { contentSlice(row.otid, it) }).toString(Charsets.UTF_8),
                attachmentsJson = checkNotNull(readPayloadBytes { attachmentsSlice(row.otid, it) }).toString(Charsets.UTF_8),
            )
        }

    @Query("DELETE FROM pending_local_messages WHERE otid = :otid")
    suspend fun deleteByOtid(otid: String)

    @Query("DELETE FROM pending_local_messages WHERE conversationId = :conversationId")
    suspend fun deleteForConversation(conversationId: String)
}
