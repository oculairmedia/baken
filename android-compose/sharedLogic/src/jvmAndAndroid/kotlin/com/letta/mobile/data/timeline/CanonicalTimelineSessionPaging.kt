package com.letta.mobile.data.timeline

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.map
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest

/** Hosts render non-ready rows as explicit body/correction/opaque states, not empty bubbles. */
fun CanonicalTimelineSession.projection(selection: TimelineEngineSelection): Flow<PagingData<TimelineProjectedRow>> =
    paging(selection).map { page -> page.map { projectTimelineRow(it, selection.scope.agentId) } }

/** Each durable publication cancels obsolete loaders and starts a selection-anchored generation. */
@OptIn(ExperimentalCoroutinesApi::class)
fun CanonicalTimelineSession.paging(selection: TimelineEngineSelection): Flow<PagingData<TimelineSettledRecord>> =
    publication.distinctUntilChanged { old, new ->
        old.selection === new.selection && old.durableRevision == new.durableRevision
    }.flatMapLatest { current ->
        if (current.selection !== selection) emptyFlow() else Pager(
            config = PagingConfig(pageSize = engine.budget.maxMetadataRows, enablePlaceholders = false,
                initialLoadSize = engine.budget.maxMetadataRows, maxSize = engine.budget.maxMetadataRows * 3),
            initialKey = selection.anchor,
            pagingSourceFactory = { TimelineLedgerPagingSource(engine, selection) },
        ).flow
    }
