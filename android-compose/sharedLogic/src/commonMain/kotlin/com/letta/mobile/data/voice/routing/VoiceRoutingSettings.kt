package com.letta.mobile.data.voice.routing

import com.letta.mobile.data.voice.WakeModelId
import com.letta.mobile.data.voice.WakeSensitivity
import kotlinx.coroutines.flow.StateFlow
import kotlin.jvm.JvmInline

/** Host agent identity at the routing boundary. */
@JvmInline
value class RoutingAgentId(/** The host agent identifier. */ val value: String)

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
    /** Agent identity. */ val id: RoutingAgentId,
    /** Display name. */ val name: String,
)

/** Host-owned routing and catalog, with device-owned sensitivity overrides. */
data class VoiceRoutingState(
    /** Available agents. */ val agents: List<VoiceRoutingAgent> = emptyList(),
    /** Default target when no chat is open. */ val primaryAgentId: RoutingAgentId? = null,
    /** Explicit host assignments, with each model used at most once. */
    val wakeAssignments: Map<RoutingAgentId, WakeModelId> = emptyMap(),
    /** Host-served models. */ val catalog: List<WakeCatalogEntry> = emptyList(),
    /** Whether this build permits development-only catalog entries. */ val allowsDevModels: Boolean = false,
    /** This device's overrides, absent when using the model default. */ val sensitivities: Map<WakeModelId, WakeSensitivity> = emptyMap(),
) {
    /** Catalog entries this build can offer to the user. */
    val selectableCatalog: List<WakeCatalogEntry> get() = catalog.filter { allowsDevModels || !it.devOnly }
}

/** Port for host-owned routing and device-local sensitivity. Implementations publish confirmed state. */
interface VoiceRoutingSettings {
    /** Current settings and catalog. */ val state: StateFlow<VoiceRoutingState>
    /** Sets the default target. */ suspend fun setPrimaryAgent(agentId: RoutingAgentId)
    /**
     * Replaces an agent's phrase (null clears it), moving the model from its previous agent if needed.
     * The host write replaces the whole list atomically. Rejected writes leave confirmed state intact.
     */
    suspend fun assign(agentId: RoutingAgentId, modelId: WakeModelId?)
    /** Stores an override on this device only; null restores the catalog default. */
    suspend fun setSensitivity(modelId: WakeModelId, sensitivity: WakeSensitivity?)
}
