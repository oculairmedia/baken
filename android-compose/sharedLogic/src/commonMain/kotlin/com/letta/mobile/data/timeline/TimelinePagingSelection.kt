package com.letta.mobile.data.timeline

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.CancellationException

/** One selection owns one Pager. Paging alone owns retry, prefetch, caching and page release. */
class TimelinePagingSelection internal constructor(
    val scope: TimelineScope,
    val generation: TimelineSelectionGeneration,
    val initialKey: TimelinePageKey?,
    val sourceFactory: () -> PagingSource<TimelinePageKey, TimelineSettledRow>,
) {
    fun pager(): Pager<TimelinePageKey, TimelineSettledRow> = Pager(
        config = PagingConfig(pageSize = 24, initialLoadSize = 48, prefetchDistance = 12,
            maxSize = 96, enablePlaceholders = false),
        initialKey = initialKey,
        pagingSourceFactory = sourceFactory,
    )
}

internal class TimelineLedgerPagingSource(
    private val scope: TimelineScope,
    private val store: TimelineBoundedStore,
    private val budget: TimelinePageBudget,
    private val register: suspend (PagingSource<TimelinePageKey, TimelineSettledRow>) -> Boolean = { true },
) : PagingSource<TimelinePageKey, TimelineSettledRow>() {
    override fun getRefreshKey(state: PagingState<TimelinePageKey, TimelineSettledRow>): TimelinePageKey? =
        state.anchorPosition?.let { state.closestItemToPosition(it)?.key }

    override suspend fun load(params: LoadParams<TimelinePageKey>): LoadResult<TimelinePageKey, TimelineSettledRow> {
        return try {
            if (!register(this) || invalid) return LoadResult.Invalid()
            val position = when (params) {
                is LoadParams.Refresh -> params.key?.let(TimelineReadPosition::Around) ?: TimelineReadPosition.Tail
                is LoadParams.Prepend -> TimelineReadPosition.After(params.key)
                is LoadParams.Append -> TimelineReadPosition.Before(params.key)
            }
            val limit = minOf(params.loadSize, budget.maxMetadataRows, 64)
            val metadata = store.readMetadata(scope, position, limit)
            require(metadata.rows.size <= limit) { "Metadata budget violated" }
            require(metadata.rows.zipWithNext().all { (a, b) -> a.key < b.key }) { "Nonunique ledger order" }
            val decoded = store.decode(scope, metadata.rows, budget.copy(maxMetadataRows = limit))
            require(decoded.decodedBytes in 0..budget.maxDecodedBodyBytes) { "Body budget violated" }
            require(decoded.projectedMessages in 0..64 && decoded.rows.size <= limit) { "Projection budget violated" }
            require(decoded.rows.map { it.key } == metadata.rows.map { it.key }) { "Decode must preserve exact metadata selection" }
            if (invalid) LoadResult.Invalid() else LoadResult.Page(decoded.rows.asReversed(), metadata.newer, metadata.older)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LoadResult.Error(failure)
        }
    }
}
