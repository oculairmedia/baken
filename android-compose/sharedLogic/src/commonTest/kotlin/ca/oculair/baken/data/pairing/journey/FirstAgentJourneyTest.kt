package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.journey.agent.SetupFailure as Failure
import ca.oculair.baken.data.pairing.journey.agent.SetupPage as Page
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import ca.oculair.baken.data.repository.modelcontrol.ProviderAuthMethod
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectForm
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectRequest
import ca.oculair.baken.data.repository.modelcontrol.ProviderField
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class FirstAgentJourneyTest {
    private class Fake : FirstAgentPorts {
        val provider = ConnectableProvider("p", "Test", "", "p", "p", false, true,
            listOf(ProviderAuthMethod("key", "Key", fields = listOf(ProviderField("key", "Key", secret = true, required = true)))),
            emptyList(),
        )
        var connected = false
        var creates = 0
        var opens = 0
        override suspend fun pendingChat() = AgentId("a").takeIf { creates == 1 }
        override suspend fun providers() = listOf(provider)
        override suspend fun resumeProvider() = provider.id.takeIf { connected }
        override suspend fun connect(request: ProviderConnectRequest) {
            check(request.fields["key"] == "accepted") { request.fields.toString() }
            connected = true
        }
        override suspend fun models(provider: String): List<SetUpModel> {
            check(connected && provider == "p")
            return listOf(SetUpModel("p/m", "Model", 0, SetUpModel.State.Ready))
        }
        override suspend fun create(name: String, model: SetUpModel, onDevice: Boolean): AgentId {
            check(!onDevice && connected && model == models("p").single() && name == "Nova")
            creates++
            yield()
            return AgentId("a")
        }
        override suspend fun openChat(id: AgentId) {
            check(id == AgentId("a") && ++opens > 1)
        }
    }

    @Test
    fun connectResumeRetryAndDoubleTap() = runTest {
        val fake = Fake()
        val ports = object : FirstOpenPorts by FirstOpenJourneyTest.Ports() { override val firstAgent = fake }
        val start = FirstOpenJourney(ports)
        start.send(FirstOpenEvent.SetUpHere)
        start.setUpHere()
        assertEquals(FirstOpenStep.BuildAgent, start.step.value)
        val agent = checkNotNull(start.agent)
        agent.listProviders()
        val form = ProviderConnectForm(agent.providers.value.single()).withValue("key", "fake-secret")
        agent.connect(form)
        assertEquals(Failure.CONNECT, agent.draft.value.failure)
        assertFalse("fake-secret" in "${agent.draft.value} $form ${form.toRequest()}")
        agent.connect(form.withValue("key", "accepted"))
        val resumed = FirstOpenJourney(ports)
        resumed.resumeAgent()
        val setup = checkNotNull(resumed.agent)
        assertEquals(Page.MODELS, setup.draft.value.page)
        setup.select(setup.models.value.single())
        setup.submit()
        assertEquals(Failure.CREATE, setup.draft.value.failure)
        setup.rename(" Nova ")
        val second = launch { setup.submit() }
        setup.submit()
        second.join()
        assertEquals(Failure.OPEN, setup.draft.value.failure)
        setup.submit()
        assertEquals(1, fake.creates)
        assertEquals(2, fake.opens)
        assertEquals(FirstOpenStep.Done, resumed.step.value)
        val restored = FirstOpenJourney(ports)
        restored.resumeAgent()
        assertEquals(FirstOpenStep.Done, restored.step.value)
        assertEquals(1, fake.creates)
    }
}
