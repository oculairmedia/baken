package com.letta.mobile.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.letta.mobile.data.model.Agent
import com.letta.mobile.data.model.AgentId
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.Flow

/**
 * Agent DAO with the bounded read path (letta-mobile-e0m5a).
 *
 * The list/scan queries historically used `SELECT *` and pulled every
 * row's `tagsJson` and `metadataJson` columns — both unbounded JSON.
 * New `*Meta` projections return [AgentMeta] — only the columns needed
 * for the agent picker / list rendering.
 */
@Dao
interface AgentDao {
    /**
     * Metadata-only projection. Stable column allowlist — no tags JSON,
     * no metadata JSON.
     */
    @Query(
        """
        SELECT id, name, model, embedding, agentType, enableSleeptime,
               createdAt, updatedAt, toolCount, blockCount
        FROM agents
        ORDER BY name ASC
        """,
    )
    fun getAllMeta(): Flow<List<AgentMeta>>

    @Query(
        """
        SELECT id, name, model, embedding, agentType, enableSleeptime,
               createdAt, updatedAt, toolCount, blockCount
        FROM agents
        ORDER BY name ASC
        """,
    )
    suspend fun getAllOnceMeta(): List<AgentMeta>

    /** Bounded UTF-8 byte slice for a single agent's description. */
    @Query("SELECT substr(CAST(description AS BLOB), :start, 262144) FROM agents WHERE id = :id")
    suspend fun descriptionSlice(id: String, start: Int): ByteArray?

    /** Bounded UTF-8 byte slice for a single agent's tags JSON. */
    @Query("SELECT substr(CAST(tagsJson AS BLOB), :start, 262144) FROM agents WHERE id = :id")
    suspend fun tagsSlice(id: String, start: Int): ByteArray?

    /** Bounded UTF-8 byte slice for a single agent's metadata JSON. */
    @Query("SELECT substr(CAST(metadataJson AS BLOB), :start, 262144) FROM agents WHERE id = :id")
    suspend fun metadataSlice(id: String, start: Int): ByteArray?

    /**
     * Legacy full-row list projection. Prefer [getAllMeta] / [getAllOnceMeta]
     * for list-shape reads.
     */
    @Query("SELECT * FROM agents ORDER BY name ASC")
    fun getAll(): Flow<List<AgentEntity>>

    @Query("SELECT * FROM agents ORDER BY name ASC")
    suspend fun getAllOnce(): List<AgentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(agents: List<AgentEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(agent: AgentEntity)

    @Query("DELETE FROM agents WHERE id NOT IN (:keepIds)")
    suspend fun deleteExcept(keepIds: List<String>)

    @Query("DELETE FROM agents WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM agents")
    suspend fun deleteAll()

    /** Reads each row's metadata and bounded payload slices from one snapshot. */
    @Transaction
    suspend fun getAllHydratedOnce(): List<Agent> = getAllOnceMeta().map { meta ->
        Agent(
            id = AgentId(meta.id),
            name = meta.name,
            description = readPayloadBytes { descriptionSlice(meta.id, it) }?.toString(Charsets.UTF_8),
            model = meta.model,
            embedding = meta.embedding,
            agentType = meta.agentType,
            enableSleeptime = meta.enableSleeptime,
            createdAt = meta.createdAt,
            updatedAt = meta.updatedAt,
            tags = AgentEntity.decodeTags(
                readPayloadBytes { tagsSlice(meta.id, it) }?.toString(Charsets.UTF_8),
            ).toImmutableList(),
            metadata = AgentEntity.decodeMetadata(
                readPayloadBytes { metadataSlice(meta.id, it) }?.toString(Charsets.UTF_8),
            ),
        )
    }
}

/**
 * Metadata projection for [AgentEntity]. Explicit allowlist — does not
 * carry the unbounded tags / metadata JSON columns.
 */
data class AgentMeta(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "name") val name: String,
    @ColumnInfo(name = "model") val model: String?,
    @ColumnInfo(name = "embedding") val embedding: String?,
    @ColumnInfo(name = "agentType") val agentType: String?,
    @ColumnInfo(name = "enableSleeptime") val enableSleeptime: Boolean?,
    @ColumnInfo(name = "createdAt") val createdAt: String?,
    @ColumnInfo(name = "updatedAt") val updatedAt: String?,
    @ColumnInfo(name = "toolCount") val toolCount: Int,
    @ColumnInfo(name = "blockCount") val blockCount: Int,
)
