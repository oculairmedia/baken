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
