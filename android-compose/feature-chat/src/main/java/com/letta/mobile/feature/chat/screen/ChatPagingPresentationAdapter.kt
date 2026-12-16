package com.letta.mobile.feature.chat.screen

import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import com.letta.mobile.data.chat.projection.ChatRenderItem
import com.letta.mobile.data.timeline.CanonicalTimelineCoordinator
import com.letta.mobile.data.timeline.CanonicalTimelinePresentation
import com.letta.mobile.data.timeline.TimelineMessageId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

/** Isolated paging-cache lifetime; disposing it never retires ingestion. */
internal fun createChatPagingPresentation(
    uiScope: CoroutineScope,
    settled: kotlinx.coroutines.flow.Flow<PagingData<ChatRenderItem>>,
    live: kotlinx.coroutines.flow.StateFlow<List<ChatRenderItem>>,
    missingTarget: kotlinx.coroutines.flow.StateFlow<String?>,
    onResidentRows: (List<ChatRenderItem>) -> Unit,
): ChatPagingPresentation {
    val job = SupervisorJob(uiScope.coroutineContext[Job])
    return ChatPagingPresentation(
        settled = settled.cachedIn(uiScope + job),
        live = live,
        missingTarget = missingTarget,
        close = { job.cancel() },
        onResidentRows = { if (job.isActive) onResidentRows(it) },
    )
}

/** Called on the UI dispatcher; the application installs this only after canonical writer gating. */
internal suspend fun createCanonicalChatPagingPresentation(
    coordinator: CanonicalTimelineCoordinator,
    owner: CanonicalTimelineCoordinator.Owner,
    uiScope: CoroutineScope,
    target: String?,
    decodeDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default,
): ChatPagingPresentation {
    val canonical = CanonicalTimelinePresentation.open(coordinator, owner, uiScope, target?.let(::TimelineMessageId))
    val job = SupervisorJob(uiScope.coroutineContext[Job])
    val scope = uiScope + job
    // Weak keys follow Paging ownership; metadata must not retain the render item.
    data class Metadata(
        val identity: TimelineMessageId,
        val revision: Long,
        val deferred: com.letta.mobile.data.timeline.TimelineBodyReference?,
        val otid: String,
        val serverId: String,
        val generation: Long,
    ) {
        fun row(item: ChatRenderItem) = CanonicalTimelinePresentation.Row(identity, revision, item, deferred, otid, serverId, generation)
    }
    val rows = java.util.WeakHashMap<ChatRenderItem, Metadata>()
    var lineage = emptyList<com.letta.mobile.data.timeline.ResidentSegmentLineage>()
    var residentGeneration: Long? = null
    return ChatPagingPresentation(
        settled = canonical.settled.map { page ->
            lineage = emptyList()
            page.map { row ->
                synchronized(rows) {
                    rows[row.item] = Metadata(row.identity, row.revision, row.deferred, row.otid, row.serverId, row.pagingGeneration)
                }
                row.item
            }
        }.cachedIn(scope),
        deferredReader = { item ->
            val row = synchronized(rows) { rows[item]?.row(item) }
            if (row?.deferred == null) null else {
                val read: DeferredBodyRead = { field, offset ->
                    canonical.readTextWindow(row, field, offset, decodeDispatcher)
                }
                read
            }
        },
        live = canonical.live,
        missingTarget = MutableStateFlow(canonical.missingTarget),
        onResidentRows = { resident ->
            if (job.isActive) {
                canonical.onResidentRows(synchronized(rows) { resident.mapNotNull { rows[it]?.row(it) } })
            }
        },
        close = {
            job.cancel()
            synchronized(rows) { rows.clear() }
            // Cleanup must survive UI scope cancellation; canonical.close only detaches the viewport.
            (uiScope + kotlinx.coroutines.NonCancellable).launch { canonical.close() }
        },
    ).also { host ->
        host.composeResident = { resident, live ->
            val current = synchronized(rows) { resident.map { requireNotNull(rows[it]).row(it) } }
            val generation = current.firstOrNull()?.pagingGeneration
            if (generation != residentGeneration) lineage = emptyList()
            residentGeneration = generation
            val composition = com.letta.mobile.data.timeline.composeResidentTimeline(current, live, lineage)
            lineage = composition.lineage
            composition
        }
    }
}
