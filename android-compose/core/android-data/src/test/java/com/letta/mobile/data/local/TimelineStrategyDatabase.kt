package com.letta.mobile.data.local

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.Query
import androidx.room.RoomDatabase

@Entity(
    tableName = "strategy_metadata",
    primaryKeys = ["scope", "eventId"],
    indices = [Index(value = ["scope", "orderKey", "eventId"], orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC])],
)
data class StrategyMetadata(val scope: String, val eventId: String, val orderKey: Long, val bodyKey: String)

@Dao
interface StrategyMetadataDao {
    @Insert
    suspend fun insert(rows: List<StrategyMetadata>)

    @Query("SELECT scope,eventId,orderKey,bodyKey FROM strategy_metadata WHERE scope=:scope ORDER BY orderKey DESC,eventId DESC")
    fun generatedOffsetPages(scope: String): androidx.paging.PagingSource<Int, StrategyMetadata>

    @Query("SELECT scope,eventId,orderKey,bodyKey FROM strategy_metadata WHERE scope=:scope ORDER BY orderKey DESC,eventId DESC LIMIT :limit OFFSET :offset")
    suspend fun offsetPage(scope: String, limit: Int, offset: Int): List<StrategyMetadata>

    @Query("SELECT scope,eventId,orderKey,bodyKey FROM strategy_metadata WHERE scope=:scope ORDER BY orderKey DESC,eventId DESC LIMIT :limit")
    suspend fun newestPage(scope: String, limit: Int): List<StrategyMetadata>

    @Query("SELECT scope,eventId,orderKey,bodyKey FROM strategy_metadata WHERE scope=:scope AND (orderKey,eventId)>(:orderKey,:eventId) ORDER BY orderKey ASC,eventId ASC LIMIT :limit")
    suspend fun newerPage(scope: String, orderKey: Long, eventId: String, limit: Int): List<StrategyMetadata>

    @Query("SELECT scope,eventId,orderKey,bodyKey FROM strategy_metadata WHERE scope=:scope AND (orderKey,eventId)<(:orderKey,:eventId) ORDER BY orderKey DESC,eventId DESC LIMIT :limit")
    suspend fun seekPage(scope: String, orderKey: Long, eventId: String, limit: Int): List<StrategyMetadata>
}

data class StrategyPageKey(val orderKey: Long, val eventId: String)

/** Test-only keyset candidate; refresh intentionally restarts at newest. */
class StrategyKeysetSource(
    private val dao: StrategyMetadataDao,
    private val scope: String,
) : androidx.paging.PagingSource<StrategyPageKey, StrategyMetadata>() {
    override fun getRefreshKey(
        state: androidx.paging.PagingState<StrategyPageKey, StrategyMetadata>,
    ): StrategyPageKey? = null

    override suspend fun load(params: LoadParams<StrategyPageKey>): LoadResult<StrategyPageKey, StrategyMetadata> {
        if (invalid) return LoadResult.Invalid()
        return try {
            val limit = params.loadSize.coerceAtMost(64)
            val key = params.key
            val rows = when (params) {
                is LoadParams.Refresh -> dao.newestPage(scope, limit)
                is LoadParams.Append -> dao.seekPage(scope, requireNotNull(key).orderKey, key.eventId, limit)
                is LoadParams.Prepend -> dao.newerPage(scope, requireNotNull(key).orderKey, key.eventId, limit).reversed()
            }
            if (invalid) return LoadResult.Invalid()
            LoadResult.Page(
                data = rows,
                prevKey = if (rows.isEmpty() || params is LoadParams.Refresh) null
                    else rows.first().let { StrategyPageKey(it.orderKey, it.eventId) },
                nextKey = if (rows.isEmpty()) null
                    else rows.last().let { StrategyPageKey(it.orderKey, it.eventId) },
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LoadResult.Error(failure)
        }
    }
}

@Database(entities = [StrategyMetadata::class], version = 1, exportSchema = false)
abstract class TimelineStrategyDatabase : RoomDatabase() {
    abstract fun metadata(): StrategyMetadataDao
}
