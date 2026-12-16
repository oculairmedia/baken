package com.letta.mobile.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Runtime-event DAO for the bounded read path.
 *
 * Load-bearing invariant (letta-mobile-e0m5a): the cursor projections exposed
 * to list/scan flows MUST NOT include `payloadJson`. Any projection that pulls
 * the payload column will trip the Android `CursorWindow` 2 MiB hard cap and
 * silently inflate `RoomRuntimeEventOutbox.events()` into an O(n²) drain.
 *
 * `payloadJson` is reachable only via [payloadFor], one BLOB at a time, after
 * the consumer has decided to hydrate a specific envelope.
 */
@Dao
interface RuntimeEventDao {
    @Query("SELECT COALESCE(MAX(eventOffset), 0) FROM runtime_events")
    suspend fun maxOffset(): Long

    @Query("SELECT MAX(eventOffset) FROM runtime_events")
    fun observeMaxOffset(): Flow<Long?>

    /**
     * Paged, metadata-only projection. Hard-LIMITs the cursor window so the
     * `events()` flow advances through offsets without re-issuing the same
     * `SELECT *` for every appended row. Callers should pass
     * [DEFAULT_PAGE_LIMIT] (256) by default.
     */
    @Query(
        """
        SELECT eventOffset, eventId, backendId, runtimeId, agentId,
               conversationId, runId, createdAtEpochMs, source,
               schemaVersion, length(payloadJson) AS payloadLength
        FROM runtime_events
        WHERE eventOffset > :afterOffset
        ORDER BY eventOffset ASC
        LIMIT :limit
        """,
    )
    suspend fun pageMetaAfterOffset(afterOffset: Long, limit: Int): List<RuntimeEventMetaRow>

    /**
     * Lazy payload accessor. Returns the raw `payloadJson` for [offset] or
     * `null` if no row exists. Callers should fetch this one BLOB at a time
     * after deciding to hydrate an envelope; never call this from a list /
     * scan cursor.
     */
    @Query("SELECT substr(CAST(payloadJson AS BLOB), :start, 262144) FROM runtime_events WHERE eventOffset = :offset")
    suspend fun payloadSlice(offset: Long, start: Int): ByteArray?

    @androidx.room.Transaction
    suspend fun payloadFor(offset: Long): String? =
        readPayloadBytes { start -> payloadSlice(offset, start) }?.toString(Charsets.UTF_8)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(rows: List<RuntimeEventEntity>)

    @Query("DELETE FROM runtime_events")
    suspend fun deleteAll()

    companion object {
        /**
         * Default paged read limit. Sized to comfortably fit inside the 2 MiB
         * CursorWindow even with worst-case meta row inflation (~8 KiB each),
         * while still draining a 10k-row backlog in ~40 pages.
         */
        const val DEFAULT_PAGE_LIMIT: Int = 256
    }
}

/**
 * Metadata projection for a single runtime-event row.
 *
 * Intentionally excludes `payloadJson`. Compose this with
 * [RuntimeEventDao.payloadFor] to hydrate an envelope lazily.
 */
data class RuntimeEventMetaRow(
    @ColumnInfo(name = "eventOffset") val eventOffset: Long,
    @ColumnInfo(name = "eventId") val eventId: String,
    @ColumnInfo(name = "backendId") val backendId: String,
    @ColumnInfo(name = "runtimeId") val runtimeId: String,
    @ColumnInfo(name = "agentId") val agentId: String?,
    @ColumnInfo(name = "conversationId") val conversationId: String?,
    @ColumnInfo(name = "runId") val runId: String?,
    @ColumnInfo(name = "createdAtEpochMs") val createdAtEpochMs: Long,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "schemaVersion") val schemaVersion: Int,
    @ColumnInfo(name = "payloadLength") val payloadLength: Long,
)
