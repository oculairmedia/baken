package com.letta.mobile.data.voice.contract

import com.letta.mobile.data.voice.WakeModelId
import com.letta.mobile.data.voice.WakeSensitivity
import com.letta.mobile.data.voice.routing.RoutingAgentId
import com.letta.mobile.data.voice.routing.VoiceRoutingAgent
import com.letta.mobile.data.voice.routing.VoiceRoutingSettings
import com.letta.mobile.data.voice.routing.VoiceRoutingState
import com.letta.mobile.data.voice.routing.WakeCatalogEntry
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

private const val MAX_ASSIGNMENTS = 8
private val agents = (0..MAX_ASSIGNMENTS).map { VoiceRoutingAgent(RoutingAgentId("agent-$it"), "Agent $it") }
private val models = (0..MAX_ASSIGNMENTS + 1).map { index ->
    WakeCatalogEntry(WakeModelId("phrase-$index"), "Phrase $index", "0".repeat(64), 1,
        WakeSensitivity(0.5f), "Test licence", devOnly = index > MAX_ASSIGNMENTS)
}

/** Reusable laws; subjects expose the fixture agents and catalog on both build configurations. */
internal abstract class VoiceRoutingSettingsContractSpec(
    subject: ContractSubject<Pair<VoiceRoutingSettings, VoiceRoutingSettings>>,
) : ContractSpec<Pair<VoiceRoutingSettings, VoiceRoutingSettings>>(subject, {
    val firstAgent = agents[0].id
    val secondAgent = agents[1].id
    val phrase = models[0].modelId

    law("a phrase has at most one agent; taking it moves the assignment") {
        first.assign(firstAgent, phrase)
        first.assign(secondAgent, phrase)
        first.state.value.wakeAssignments shouldBe mapOf(secondAgent to phrase)
    }
    law("the primary agent can set, replace and clear its phrase") {
        first.setPrimaryAgent(firstAgent)
        first.assign(firstAgent, phrase)
        first.state.value.wakeAssignments shouldBe mapOf(firstAgent to phrase)
        first.assign(firstAgent, models[1].modelId)
        first.state.value.wakeAssignments shouldBe mapOf(firstAgent to models[1].modelId)
        first.assign(firstAgent, null)
        first.state.value.wakeAssignments shouldBe emptyMap()
        first.state.value.primaryAgentId shouldBe firstAgent
    }
    law("a ninth distinct assignment is rejected without changing the first eight") {
        val expected = agents.zip(models).take(MAX_ASSIGNMENTS).associate { (agent, model) -> agent.id to model.modelId }
        expected.forEach { (agent, model) -> first.assign(agent, model) }
        first.assign(agents.last().id, models[MAX_ASSIGNMENTS].modelId)
        first.state.value.wakeAssignments shouldBe expected
    }
    law("development-only models are selectable only on an allowed build") {
        val restricted = models.last()
        first.state.value.selectableCatalog shouldBe models.dropLast(1)
        second.state.value.selectableCatalog shouldBe models
        first.assign(firstAgent, restricted.modelId)
        first.state.value.wakeAssignments shouldBe emptyMap()
        second.assign(firstAgent, restricted.modelId)
        second.state.value.wakeAssignments shouldBe mapOf(firstAgent to restricted.modelId)
    }
    law("local sensitivity overrides leave host routing unchanged and can be cleared") {
        first.assign(firstAgent, phrase)
        val hostState = first.state.value
        first.setSensitivity(phrase, WakeSensitivity(0.75f))
        first.state.value shouldBe hostState.copy(sensitivities = mapOf(phrase to WakeSensitivity(0.75f)))
        first.setSensitivity(phrase, null)
        first.state.value shouldBe hostState
    }
})

private class FakeVoiceRoutingSettings(allowsDevModels: Boolean) : VoiceRoutingSettings {
    private val mutable = MutableStateFlow(VoiceRoutingState(agents = agents, catalog = models, allowsDevModels = allowsDevModels))
    override val state = mutable

    override suspend fun setPrimaryAgent(agentId: RoutingAgentId) {
        mutable.update { it.copy(primaryAgentId = agentId) }
    }

    override suspend fun assign(agentId: RoutingAgentId, modelId: WakeModelId?) {
        mutable.update { current ->
            if (modelId != null && current.selectableCatalog.none { it.modelId == modelId }) return@update current
            val remaining = current.wakeAssignments.filterValues { it != modelId } - agentId
            val next = if (modelId == null) remaining else remaining + (agentId to modelId)
            if (next.size > MAX_ASSIGNMENTS) current else current.copy(wakeAssignments = next)
        }
    }

    override suspend fun setSensitivity(modelId: WakeModelId, sensitivity: WakeSensitivity?) {
        mutable.update {
            val remaining = it.sensitivities - modelId
            it.copy(sensitivities = if (sensitivity == null) remaining else remaining + (modelId to sensitivity))
        }
    }
}

/** Runs the routing laws against the in-memory implementation. */
internal class FakeVoiceRoutingSettingsContractSpec : VoiceRoutingSettingsContractSpec(
    ContractSubject("FakeVoiceRoutingSettings", create = { FakeVoiceRoutingSettings(false) to FakeVoiceRoutingSettings(true) }),
)

/**
 * A host serving `voice.v2.settings.*` and `voice.v2.wake.catalog` over the fixture catalog, enforcing the contract's
 * write rules (at most eight assignments, one agent per model, revision checks), so the laws hold for the real adapter.
 */
private class FakeV2Host : com.letta.mobile.data.voice.host.client.HostVoiceLink {
    private var revision = 0
    private var primary: String? = null
    private var assignments: List<Pair<String, String>> = emptyList()

    override val hostCapabilities: Set<String> = setOf("voice_endpoint_v2")

    override suspend fun call(method: String, params: kotlinx.serialization.json.JsonObject): com.letta.mobile.data.voice.host.client.HostVoiceReply =
        when (method) {
            "voice.v2.settings.get" -> ok(settings())
            "voice.v2.wake.catalog" -> ok(kotlinx.serialization.json.buildJsonObject {
                put("contract_version", kotlinx.serialization.json.JsonPrimitive(2))
                put("revision", kotlinx.serialization.json.JsonPrimitive("c-1"))
                put("entries", kotlinx.serialization.json.JsonArray(models.map { model ->
                    kotlinx.serialization.json.buildJsonObject {
                        put("model_id", kotlinx.serialization.json.JsonPrimitive(model.modelId.value))
                        put("label", kotlinx.serialization.json.JsonPrimitive(model.label))
                        put("sha256", kotlinx.serialization.json.JsonPrimitive(model.sha256))
                        put("size_bytes", kotlinx.serialization.json.JsonPrimitive(model.sizeBytes))
                        put("default_sensitivity", kotlinx.serialization.json.JsonPrimitive(model.defaultSensitivity.value))
                        put("licence", kotlinx.serialization.json.JsonPrimitive(model.licence))
                        put("dev_only", kotlinx.serialization.json.JsonPrimitive(model.devOnly))
                    }
                }))
            })
            "voice.v2.settings.set" -> write(params)
            else -> com.letta.mobile.data.voice.host.client.HostVoiceReply(false, error = "voice.unsupported")
        }

    override fun stream(method: String, params: kotlinx.serialization.json.JsonObject) = kotlinx.coroutines.flow.emptyFlow<kotlinx.serialization.json.JsonObject>()

    private fun write(params: kotlinx.serialization.json.JsonObject): com.letta.mobile.data.voice.host.client.HostVoiceReply {
        val expected = (params["expected_revision"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        if (expected != null && expected != "rev-$revision") return com.letta.mobile.data.voice.host.client.HostVoiceReply(false, error = "voice.revision_conflict")
        (params["wake_assignments"] as? kotlinx.serialization.json.JsonArray)?.let { list ->
            val next = list.map { row ->
                val obj = row as kotlinx.serialization.json.JsonObject
                (obj["agent_id"] as kotlinx.serialization.json.JsonPrimitive).content to (obj["model_id"] as kotlinx.serialization.json.JsonPrimitive).content
            }
            if (next.size > MAX_ASSIGNMENTS || next.map { it.second }.toSet().size != next.size) {
                return com.letta.mobile.data.voice.host.client.HostVoiceReply(false, error = "voice.invalid_request")
            }
            assignments = next
        }
        (params["primary_agent_id"] as? kotlinx.serialization.json.JsonPrimitive)?.let { primary = it.content }
        revision++
        return ok(settings())
    }

    private fun settings() = kotlinx.serialization.json.buildJsonObject {
        put("contract_version", kotlinx.serialization.json.JsonPrimitive(2))
        put("revision", kotlinx.serialization.json.JsonPrimitive("rev-$revision"))
        primary?.let { put("primary_agent_id", kotlinx.serialization.json.JsonPrimitive(it)) }
        put("wake_assignments", kotlinx.serialization.json.JsonArray(assignments.map { (agent, model) ->
            kotlinx.serialization.json.buildJsonObject {
                put("agent_id", kotlinx.serialization.json.JsonPrimitive(agent))
                put("model_id", kotlinx.serialization.json.JsonPrimitive(model))
            }
        }))
    }

    private fun ok(result: kotlinx.serialization.json.JsonObject) = com.letta.mobile.data.voice.host.client.HostVoiceReply(true, result)
}

/** The host-backed adapter, built and refreshed against a fake v2 host, on a build without and with dev models. */
private suspend fun hostRouting(allowDevOnly: Boolean): VoiceRoutingSettings {
    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
    val routing = com.letta.mobile.data.voice.routing.HostVoiceRouting(FakeV2Host(), kotlinx.coroutines.flow.flowOf(agents), null, scope, allowDevOnly)
    routing.refresh()
    return routing
}

/** Runs the routing laws against the adapter backed by the host's `voice.v2.settings.*`. */
internal class HostVoiceRoutingContractSpec : VoiceRoutingSettingsContractSpec(
    ContractSubject("HostVoiceRouting(fake v2 host)", create = { hostRouting(false) to hostRouting(true) }),
)
