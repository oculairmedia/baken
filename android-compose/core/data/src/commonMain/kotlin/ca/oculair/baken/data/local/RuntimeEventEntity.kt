package ca.oculair.baken.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.EpochMillis
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.runtime.RuntimeEventEnvelope
import ca.oculair.baken.runtime.RuntimeEventId
import ca.oculair.baken.runtime.RuntimeEventOffset
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeEventSource
import ca.oculair.baken.runtime.RuntimeId
import kotlinx.serialization.json.Json

@Entity(
    tableName = "runtime_events",
    indices = [
        Index(value = ["eventId"], unique = true),
        Index(value = ["backendId", "runtimeId", "eventOffset"]),
        Index(value = ["conversationId"]),
        Index(value = ["agentId"]),
        Index(value = ["runId"]),
    ],
)
data class RuntimeEventEntity(
    @PrimaryKey val eventOffset: Long,
    val eventId: String,
    val backendId: String,
    val runtimeId: String,
    val agentId: String? = null,
    val conversationId: String? = null,
    val runId: String? = null,
    val createdAtEpochMs: Long,
    val source: String,
    val schemaVersion: Int,
    val payloadJson: String,
) {
    fun toEnvelope(json: Json): RuntimeEventEnvelope = RuntimeEventEnvelope(
        offset = RuntimeEventOffset(eventOffset),
        eventId = RuntimeEventId(eventId),
        backendId = BackendId(backendId),
        runtimeId = RuntimeId(runtimeId),
        agentId = agentId?.let(::AgentId),
        conversationId = conversationId?.let(::ConversationId),
        runId = runId?.let(::RunId),
        createdAt = EpochMillis(createdAtEpochMs),
        source = RuntimeEventSource.valueOf(source),
        schemaVersion = schemaVersion,
        payload = json.decodeFromString(RuntimeEventPayload.serializer(), payloadJson),
    )

    companion object {
        fun fromEnvelope(envelope: RuntimeEventEnvelope, json: Json): RuntimeEventEntity =
            RuntimeEventEntity(
                eventOffset = envelope.offset.value,
                eventId = envelope.eventId.value,
                backendId = envelope.backendId.value,
                runtimeId = envelope.runtimeId.value,
                agentId = envelope.agentId?.value,
                conversationId = envelope.conversationId?.value,
                runId = envelope.runId?.value,
                createdAtEpochMs = envelope.createdAt.value,
                source = envelope.source.name,
                schemaVersion = envelope.schemaVersion,
                payloadJson = json.encodeToString(RuntimeEventPayload.serializer(), envelope.payload),
            )
    }
}
