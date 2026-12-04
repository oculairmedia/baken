package com.letta.mobile.data.voice.contract

import com.letta.mobile.data.voice.routing.VoiceAgentId
import com.letta.mobile.data.voice.routing.VoiceRoutingSettings
import com.letta.mobile.data.voice.routing.VoiceRoutingState
import com.letta.mobile.data.voice.routing.WakeModelId
import com.letta.mobile.data.voice.WakeSensitivity
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Contract laws for a routing implementation; Kotest commonTest wiring is supplied by kotest-sharedlogic. */
abstract class VoiceRoutingSettingsContract(create: () -> VoiceRoutingSettings) : FunSpec({
    val first = VoiceAgentId("agent-first")
    val second = VoiceAgentId("agent-second")
    val phrase = WakeModelId("hello")

    test("assigning a taken phrase moves it to the new agent") {
        val settings = create()
        settings.assign(phrase, first)
        settings.assign(phrase, second)
        settings.state.value.assignments shouldBe mapOf(phrase to second)
    }
    test("the primary agent can be assigned a phrase") {
        val settings = create()
        settings.setPrimaryAgent(first)
        settings.assign(phrase, first)
        settings.state.value.primaryAgentId shouldBe first
        settings.state.value.assignments[phrase] shouldBe first
    }
    test("removing a phrase leaves it unassigned") {
        val settings = create()
        settings.assign(phrase, first)
        settings.assign(phrase, null)
        settings.state.value.assignments.containsKey(phrase) shouldBe false
    }
})

/** In-memory implementation for exercising the contract independently of a host. */
private class FakeVoiceRoutingSettings : VoiceRoutingSettings {
    private val mutable = MutableStateFlow(VoiceRoutingState())
    override val state: StateFlow<VoiceRoutingState> = mutable
    override suspend fun setPrimaryAgent(agentId: VoiceAgentId) { mutable.value = mutable.value.copy(primaryAgentId = agentId) }
    override suspend fun assign(modelId: WakeModelId, agentId: VoiceAgentId?) {
        val assignments = mutable.value.assignments.filterValues { it != agentId || agentId == null } - modelId
        mutable.value = mutable.value.copy(assignments = if (agentId == null) assignments else assignments + (modelId to agentId))
    }
    override suspend fun setSensitivity(modelId: WakeModelId, sensitivity: WakeSensitivity?) {
        val values = mutable.value.sensitivities - modelId
        mutable.value = mutable.value.copy(sensitivities = if (sensitivity == null) values else values + (modelId to sensitivity))
    }
}

/** Runs the routing laws against the fake until the host adapter can run them too. */
class FakeVoiceRoutingSettingsContract : VoiceRoutingSettingsContract(::FakeVoiceRoutingSettings)
