package com.letta.mobile.data.voice.routing

import com.letta.mobile.data.storage.SecureSettingsStore
import com.letta.mobile.data.voice.WakeModelId
import com.letta.mobile.data.voice.WakeSensitivity
import com.letta.mobile.data.voice.host.client.HostVoiceLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * [VoiceRoutingSettings] over the host's voice-endpoint v2 settings: the primary agent and the per-agent wake phrases are
 * read with `voice.v2.settings.get` and written with `voice.v2.settings.set` (the whole assignment list, against the
 * revision read), the catalog with `voice.v2.wake.catalog`; [agents] lists the agents to choose from (the session's
 * roster). The per-model sensitivity stays on this device, in [settings]. Published state is always what the host
 * confirmed; a refused or failed write re-reads, so the rows show what the host holds.
 *
 * Agent identities stay [RoutingAgentId] here and are written as the contract's plain `agent_id` strings: this package
 * never imports the app's model ids. Dev-only (non-commercial) catalog models are selectable only when [allowDevOnly]
 * (a debuggable build), and an assignment to one is refused locally on any other build.
 */
class HostVoiceRouting(
    private val link: HostVoiceLink,
    private val agents: Flow<List<VoiceRoutingAgent>>,
    private val settings: SecureSettingsStore?,
    scope: CoroutineScope,
    /** Whether non-commercial (dev-only) wake models may be offered: a debuggable build only. */
    private val allowDevOnly: Boolean = false,
) : VoiceRoutingSettings {
    private val mutable = MutableStateFlow(VoiceRoutingState(allowsDevModels = allowDevOnly, sensitivities = storedSensitivities()))
    private val lock = Mutex()
    private var revision: String? = null

    override val state: StateFlow<VoiceRoutingState> = mutable.asStateFlow()

    init {
        scope.launch { agents.collect { list -> mutable.update { it.copy(agents = list) } } }
        scope.launch { refresh() }
    }

    /** Reads the host's settings and catalog again; a host without the v2 capability leaves the state empty. */
    suspend fun refresh() = lock.withLock { read() }

    override suspend fun setPrimaryAgent(agentId: RoutingAgentId) = lock.withLock {
        write(buildJsonObject { put("primary_agent_id", agentId.value) })
    }

    override suspend fun assign(agentId: RoutingAgentId, modelId: WakeModelId?) = lock.withLock {
        val current = mutable.value
        if (modelId != null && current.selectableCatalog.none { it.modelId == modelId }) return@withLock
        val remaining = current.wakeAssignments.filterValues { it != modelId } - agentId
        val next = if (modelId == null) remaining else remaining + (agentId to modelId)
        if (next.size > MAX_ASSIGNMENTS) return@withLock
        write(buildJsonObject {
            put("wake_assignments", buildJsonArray {
                next.forEach { (agent, model) -> add(buildJsonObject { put("agent_id", agent.value); put("model_id", model.value) }) }
            })
        })
    }

    override suspend fun setSensitivity(modelId: WakeModelId, sensitivity: WakeSensitivity?) {
        val next = mutable.value.sensitivities.let { if (sensitivity == null) it - modelId else it + (modelId to sensitivity) }
        settings?.putString(SENSITIVITY_KEY, next.entries.joinToString(";") { "${it.key.value}=${it.value.value}" })
        mutable.update { it.copy(sensitivities = next) }
    }

    private suspend fun read() {
        if (CAPABILITY !in link.hostCapabilities) return
        val settingsResult = call(SETTINGS_GET, JsonObject(emptyMap())) ?: return
        val catalog = call(WAKE_CATALOG, JsonObject(emptyMap()))
        apply(settingsResult, catalog?.let(::catalogOf))
    }

    private suspend fun write(change: JsonObject) {
        if (CAPABILITY !in link.hostCapabilities) return
        val params = buildJsonObject {
            put("contract_version", CONTRACT_VERSION)
            change.forEach { (key, value) -> put(key, value) }
            revision?.let { put("expected_revision", it) }
        }
        val result = call(SETTINGS_SET, params)
        if (result == null) {
            // A stale revision or a refused write: re-read, so the rows show what the host holds.
            read()
            return
        }
        apply(result, null)
    }

    private fun apply(result: JsonObject, catalog: List<WakeCatalogEntry>?) {
        revision = result.text("revision")
        val primary = result.text("primary_agent_id")?.let(::RoutingAgentId)
        val assignments = (result["wake_assignments"] as? JsonArray).orEmpty().mapNotNull { element ->
            val row = element as? JsonObject ?: return@mapNotNull null
            val model = row.text("model_id") ?: return@mapNotNull null
            val agent = row.text("agent_id") ?: return@mapNotNull null
            RoutingAgentId(agent) to WakeModelId(model)
        }.toMap()
        mutable.update { it.copy(primaryAgentId = primary, wakeAssignments = assignments, catalog = catalog ?: it.catalog) }
    }

    private fun catalogOf(result: JsonObject): List<WakeCatalogEntry> = (result["entries"] as? JsonArray).orEmpty().mapNotNull { element ->
        val row = element as? JsonObject ?: return@mapNotNull null
        // The shared openWakeWord front end (mel, embedding) is served by the catalog too, but it is not a phrase.
        if (row.text("model_id") in FRONT_END_MODELS) return@mapNotNull null
        runCatching {
            WakeCatalogEntry(
                modelId = WakeModelId(row.text("model_id") ?: return@mapNotNull null),
                label = row.text("label") ?: return@mapNotNull null,
                sha256 = row.text("sha256").orEmpty(),
                sizeBytes = (row["size_bytes"] as? JsonPrimitive)?.longOrNull ?: 0L,
                defaultSensitivity = WakeSensitivity((row["default_sensitivity"] as? JsonPrimitive)?.floatOrNull ?: WakeSensitivity.Default.value),
                licence = row.text("licence").orEmpty(),
                devOnly = (row["dev_only"] as? JsonPrimitive)?.booleanOrNull == true,
            )
        }.getOrNull()
    }

    private suspend fun call(method: String, params: JsonObject): JsonObject? = try {
        val reply = link.call(method, params)
        if (reply.success) reply.result as? JsonObject else null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun storedSensitivities(): Map<WakeModelId, WakeSensitivity> =
        settings?.getString(SENSITIVITY_KEY).orEmpty().split(';').mapNotNull { pair ->
            val (model, value) = pair.split('=').takeIf { it.size == 2 } ?: return@mapNotNull null
            runCatching { WakeModelId(model) to WakeSensitivity(value.toFloat()) }.getOrNull()
        }.toMap()

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private companion object {
        const val CAPABILITY = "voice_endpoint_v2"
        const val SETTINGS_GET = "voice.v2.settings.get"
        const val SETTINGS_SET = "voice.v2.settings.set"
        const val WAKE_CATALOG = "voice.v2.wake.catalog"
        const val CONTRACT_VERSION = 2
        const val MAX_ASSIGNMENTS = 8
        const val SENSITIVITY_KEY = "voice.wake.sensitivity"
        val FRONT_END_MODELS = setOf("melspectrogram", "embedding_model")
    }
}
