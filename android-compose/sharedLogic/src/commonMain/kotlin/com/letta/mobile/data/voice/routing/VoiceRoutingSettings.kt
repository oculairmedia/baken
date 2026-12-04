package com.letta.mobile.data.voice.routing

import com.letta.mobile.data.voice.WakeSensitivity
import kotlinx.coroutines.flow.StateFlow
import kotlin.jvm.JvmInline

/** Agent identity at the host routing boundary. */
@JvmInline
value class VoiceAgentId(/** The host agent identifier. */ val value: String)

/** Identity of a host-served wake model. */
@JvmInline
value class WakeModelId(/** The host's stable model identifier. */ val value: String)

/** A model advertised by the host; sensitivity is only a suggested device default. */
data class WakeCatalogEntry(
    /** Stable model identity. */ val modelId: WakeModelId,
    /** Human-readable phrase. */ val label: String,
    /** SHA-256 of the model bytes. */ val sha256: String,
    /** Model size in bytes. */ val sizeBytes: Long,
    /** Suggested sensitivity for a device. */ val defaultSensitivity: WakeSensitivity,
    /** Model licensing terms. */ val licence: String,
    /** Whether the model is restricted to development and non-commercial use. */ val devOnly: Boolean,
)

/** An agent offered by the host. */
data class VoiceRoutingAgent(
    /** Agent identity. */ val id: VoiceAgentId,
    /** Display name. */ val name: String,
)

/** Host-owned routing and catalog, with device-owned sensitivity overrides. */
data class VoiceRoutingState(
    /** Available agents. */ val agents: List<VoiceRoutingAgent> = emptyList(),
    /** Default target when no chat is open. */ val primaryVoiceAgentId: VoiceAgentId? = null,
    /** Each model maps to at most one agent. */ val assignments: Map<WakeModelId, VoiceAgentId> = emptyMap(),
    /** Host-served models. */ val catalog: List<WakeCatalogEntry> = emptyList(),
    /** This device's overrides, absent when using the model default. */ val sensitivities: Map<WakeModelId, WakeSensitivity> = emptyMap(),
)

/** Port for host-owned routing and device-local sensitivity. Implementations publish confirmed state. */
interface VoiceRoutingSettings {
    /** Current settings and catalog. */ val state: StateFlow<VoiceRoutingState>
    /** Sets the default target. */ suspend fun setPrimaryAgent(agentId: VoiceAgentId)
    /** Assigns a model, moving it from any previous agent; null removes the assignment. */
    suspend fun assign(modelId: WakeModelId, agentId: VoiceAgentId?)
    /** Stores an override on this device only; null restores the catalog default. */
    suspend fun setSensitivity(modelId: WakeModelId, sensitivity: WakeSensitivity?)
}
