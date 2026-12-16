package com.letta.mobile.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.Conversation
import com.letta.mobile.data.model.ConversationId
import kotlinx.coroutines.flow.Flow

/**
 * Conversation DAO with the bounded read path (letta-mobile-e0m5a).
 *
 * List/scan queries (`observeForAgent`, `getForAgentOnce`, `getAllOnce`)
 * historically used `SELECT *` and pulled every row's full state — including
 * the unbounded `summary`, `inContextMessageIdsJson`, and
 * `isolatedBlockIdsJson` columns. On conversations with long summaries or
 * many in-context message ids this silently exceeded the 2 MiB CursorWindow
 * cap and inflated hydrate cost.
 *
 * New `*Meta` projections return [ConversationMeta] — only the columns
 * needed for list rendering. The full row is reachable via [getByIdOnce],
 * which is unchanged.
 */
@Dao
interface ConversationDao {
    /**
     * Metadata-only projection. Stable column allowlist — no summary, no
     * in-context id JSON, no isolated block JSON, no cached-at.
     */
    @Query(
        """
        SELECT id, agentId, createdAt, updatedAt, lastMessageAt, archived, archivedAt
        FROM conversations
        WHERE agentId = :agentId
        ORDER BY COALESCE(lastMessageAt, updatedAt, createdAt, id) DESC
        """,
    )
    fun observeForAgentMeta(agentId: String): Flow<List<ConversationMeta>>

    @Query(
        """
        SELECT id, agentId, createdAt, updatedAt, lastMessageAt, archived, archivedAt
        FROM conversations
        WHERE agentId = :agentId
        ORDER BY COALESCE(lastMessageAt, updatedAt, createdAt, id) DESC
        """,
    )
    suspend fun getForAgentOnceMeta(agentId: String): List<ConversationMeta>

    @Query(
        """
        SELECT id, agentId, createdAt, updatedAt, lastMessageAt, archived, archivedAt
        FROM conversations
        ORDER BY COALESCE(lastMessageAt, updatedAt, createdAt, id) DESC
        """,
    )
    suspend fun getAllOnceMeta(): List<ConversationMeta>

    /** Bounded UTF-8 byte slice for a single conversation's summary. */
    @Query("SELECT substr(CAST(summary AS BLOB), :start, 262144) FROM conversations WHERE id = :id")
    suspend fun summarySlice(id: String, start: Int): ByteArray?

    /** Bounded UTF-8 byte slice for a single conversation's in-context IDs. */
    @Query("SELECT substr(CAST(inContextMessageIdsJson AS BLOB), :start, 262144) FROM conversations WHERE id = :id")
    suspend fun inContextMessageIdsSlice(id: String, start: Int): ByteArray?

    /** Bounded UTF-8 byte slice for a single conversation's isolated block IDs. */
    @Query("SELECT substr(CAST(isolatedBlockIdsJson AS BLOB), :start, 262144) FROM conversations WHERE id = :id")
    suspend fun isolatedBlockIdsSlice(id: String, start: Int): ByteArray?

    /**
     * Legacy full-row projection for callers that genuinely need every
     * column. **Use [getByIdOnce] when possible** — the list-shape SELECT *
     * is the bounded invariant's most fragile surface.
     */
    @Query(
        """
        SELECT * FROM conversations
        WHERE agentId = :agentId
        ORDER BY COALESCE(lastMessageAt, updatedAt, createdAt, id) DESC
        """,
    )
    fun observeForAgent(agentId: String): Flow<List<ConversationEntity>>

    @Query(
        """
        SELECT * FROM conversations
        WHERE agentId = :agentId
        ORDER BY COALESCE(lastMessageAt, updatedAt, createdAt, id) DESC
        """,
    )
    suspend fun getForAgentOnce(agentId: String): List<ConversationEntity>

    @Query(
        """
        SELECT * FROM conversations
        ORDER BY COALESCE(lastMessageAt, updatedAt, createdAt, id) DESC
        """,
    )
    suspend fun getAllOnce(): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE id = :conversationId LIMIT 1")
    suspend fun getByIdOnce(conversationId: String): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(conversation: ConversationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(conversations: List<ConversationEntity>)

    @Query("DELETE FROM conversations WHERE id = :conversationId")
    suspend fun delete(conversationId: String)

    @Query("DELETE FROM conversations WHERE agentId = :agentId")
    suspend fun deleteForAgent(agentId: String)

    @Query("DELETE FROM conversations WHERE agentId = :agentId AND id NOT IN (:keepIds)")
    suspend fun deleteForAgentExcept(agentId: String, keepIds: List<String>)

    @Query("DELETE FROM conversations")
    suspend fun deleteAll()

    @Query("DELETE FROM conversation_refresh_state")
    suspend fun deleteAllRefreshStates()

    @Query("SELECT * FROM conversation_refresh_state WHERE agentId = :agentId LIMIT 1")
    suspend fun getRefreshState(agentId: String): ConversationRefreshEntity?

    @Query("SELECT * FROM conversation_refresh_state")
    suspend fun getAllRefreshStatesOnce(): List<ConversationRefreshEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRefreshState(state: ConversationRefreshEntity)

    /** Reads each row's metadata and bounded payload slices from one snapshot. */
    @Transaction
    suspend fun getAllHydratedOnce(): List<Conversation> = getAllOnceMeta().map { meta ->
        Conversation(
            id = ConversationId(meta.id),
            agentId = AgentId(meta.agentId),
            summary = readPayloadBytes { summarySlice(meta.id, it) }?.toString(Charsets.UTF_8),
            createdAt = meta.createdAt,
            updatedAt = meta.updatedAt,
            lastMessageAt = meta.lastMessageAt,
            archived = meta.archived,
            archivedAt = meta.archivedAt,
            inContextMessageIds = ConversationEntity.decodeStringList(
                readPayloadBytes { inContextMessageIdsSlice(meta.id, it) }?.toString(Charsets.UTF_8),
            ),
            isolatedBlockIds = ConversationEntity.decodeStringList(
                readPayloadBytes { isolatedBlockIdsSlice(meta.id, it) }?.toString(Charsets.UTF_8),
            ),
        )
    }

    @Transaction
    suspend fun replaceForAgent(agentId: String, conversations: List<ConversationEntity>, refreshedAtMillis: Long) {
        if (conversations.isEmpty()) {
            deleteForAgent(agentId)
        } else {
            upsertAll(conversations)
            deleteForAgentExcept(agentId, conversations.map { it.id })
        }
        upsertRefreshState(ConversationRefreshEntity(agentId = agentId, lastRefreshAtMillis = refreshedAtMillis))
    }
}

/**
 * Metadata projection for [ConversationEntity]. Explicit allowlist — does
 * not carry the unbounded summary / in-context / isolated-block JSON
 * columns.
 */
data class ConversationMeta(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "agentId") val agentId: String,
    @ColumnInfo(name = "createdAt") val createdAt: String?,
    @ColumnInfo(name = "updatedAt") val updatedAt: String?,
    @ColumnInfo(name = "lastMessageAt") val lastMessageAt: String?,
    @ColumnInfo(name = "archived") val archived: Boolean?,
    @ColumnInfo(name = "archivedAt") val archivedAt: String?,
)
