package com.letta.mobile.data.local

import androidx.room.withTransaction
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.runtime.BackendId
import com.letta.mobile.runtime.ConversationId
import com.letta.mobile.runtime.EpochMillis
import com.letta.mobile.runtime.RunId
import com.letta.mobile.runtime.RuntimeEventDraft
import com.letta.mobile.runtime.RuntimeEventEnvelope
import com.letta.mobile.runtime.RuntimeEventId
import com.letta.mobile.runtime.RuntimeEventOffset
import com.letta.mobile.runtime.RuntimeEventOutbox
import com.letta.mobile.runtime.RuntimeEventPayload
import com.letta.mobile.runtime.RuntimeEventSource
import com.letta.mobile.runtime.RuntimeId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json

/**
 * Room-backed [RuntimeEventOutbox].
 *
 * Bounded read path (letta-mobile-e0m5a): the events flow projects only the
 * metadata columns, advances a typed cursor on each emission, and only
 * fetches the JSON payload for an envelope after deciding to hydrate it.
 *
 * The previous implementation re-issued `SELECT *` on every
 * `observeMaxOffset` tick. With non-trivial payload sizes, the unbounded
 * query (a) inflates into an O(n²) drain as the backlog grows and (b) trips
 * the Android `CursorWindow` 2 MiB hard cap when any single row's
 * `payloadJson` crosses the limit.
 *
 * The new path:
 *   1. reads `MAX(eventOffset)` to detect growth,
 *   2. fetches the next metadata page sized to [RuntimeEventDao.DEFAULT_PAGE_LIMIT],
 *   3. advances [cursor] past each emitted envelope,
 *   4. fetches the payload BLOB one row at a time when the envelope is
 *      materialised.
 *
 * [cursor] is advanced *after* emission; the next page begins strictly past
 * the last emitted offset, so any re-subscription cannot replay prior rows.
 */
class RoomRuntimeEventOutbox(
    private val database: LettaDatabase,
    private val eventIdFactory: (RuntimeEventDraft, RuntimeEventOffset) -> RuntimeEventId = { _, offset ->
        RuntimeEventId("runtime-event-${offset.value}")
    },
    private val clock: () -> EpochMillis = { EpochMillis(System.currentTimeMillis()) },
    private val pageLimit: Int = RuntimeEventDao.DEFAULT_PAGE_LIMIT,
) : RuntimeEventOutbox {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override suspend fun append(draft: RuntimeEventDraft): RuntimeEventEnvelope =
        appendAll(listOf(draft)).single()

    override suspend fun appendAll(drafts: List<RuntimeEventDraft>): List<RuntimeEventEnvelope> {
        if (drafts.isEmpty()) return emptyList()

        return database.withTransaction {
            val firstOffset = database.runtimeEventDao().maxOffset() + 1L
            val envelopes = drafts.mapIndexed { index, draft ->
                val offset = RuntimeEventOffset(firstOffset + index)
                RuntimeEventEnvelope(
                    offset = offset,
                    eventId = eventIdFactory(draft, offset),
                    backendId = draft.backendId,
                    runtimeId = draft.runtimeId,
                    agentId = draft.agentId,
                    conversationId = draft.conversationId,
                    runId = draft.runId,
                    createdAt = clock(),
                    source = draft.source,
                    payload = draft.payload,
                )
            }
            database.runtimeEventDao().insert(envelopes.map { RuntimeEventEntity.fromEnvelope(it, json) })
            envelopes
        }
    }

    override fun events(afterOffset: RuntimeEventOffset): Flow<RuntimeEventEnvelope> = flow {
        var cursor = afterOffset
        val dao = database.runtimeEventDao()
        dao.observeMaxOffset().collect { maxOffset ->
            if (maxOffset == null || maxOffset <= cursor.value) {
                return@collect
            }

            while (cursor.value < maxOffset) {
                val page = dao.pageMetaAfterOffset(afterOffset = cursor.value, limit = pageLimit)
                if (page.isEmpty()) break
                page.forEach { row ->
                    val rowOffset = RuntimeEventOffset(row.eventOffset)
                    if (rowOffset <= cursor) return@forEach

                    val payloadJson = dao.payloadFor(row.eventOffset)
                    if (payloadJson == null) {
                        cursor = rowOffset
                        return@forEach
                    }
                    val envelope = RuntimeEventEnvelope(
                        offset = rowOffset,
                        eventId = RuntimeEventId(row.eventId),
                        backendId = BackendId(row.backendId),
                        runtimeId = RuntimeId(row.runtimeId),
                        agentId = row.agentId?.let(::AgentId),
                        conversationId = row.conversationId?.let(::ConversationId),
                        runId = row.runId?.let(::RunId),
                        createdAt = EpochMillis(row.createdAtEpochMs),
                        source = RuntimeEventSource.valueOf(row.source),
                        schemaVersion = row.schemaVersion,
                        payload = json.decodeFromString(
                            RuntimeEventPayload.serializer(),
                            payloadJson,
                        ),
                    )
                    emit(envelope)
                    cursor = envelope.offset
                }
            }
        }
    }
}
