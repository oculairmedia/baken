package ca.oculair.baken.data.timeline.presentation

import androidx.paging.PagingData
import kotlinx.coroutines.flow.Flow

/**
 * A single feed window for consumers that render live rows beside paged history.
 *
 * @property live Latest live rows from this window.
 * @property settled Stable archive flow for the window; its identity keys the UI paging collector.
 */
class FeedFrame<Live, Row : Any> internal constructor(val live: Live, val settled: Flow<PagingData<Row>>)
