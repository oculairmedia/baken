package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.journey.agent.SetupFailure as Failure
import ca.oculair.baken.data.pairing.journey.agent.SetupPage as Page
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import ca.oculair.baken.data.repository.modelcontrol.ProviderAuthMethod
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectForm
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectRequest
import ca.oculair.baken.data.repository.modelcontrol.ProviderField
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FirstAgentJourneyTest {
    internal class Fake : FirstAgentPorts {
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
        override suspend fun create(name: String, model: SetUpModel, onDevice: Boolean, committing: () -> Unit): AgentId {
            check(!onDevice && connected && model == models("p").single() && name == "Nova")
            committing()
            creates++
            yield()
            return AgentId("a")
        }
        override suspend fun openChat(id: AgentId) {
            check(id == AgentId("a") && ++opens > 1)
        }
        override suspend fun goHome(id: AgentId) = check(id == AgentId("a"))
    }

    @Test
    fun lostResponseOpensRecoveredAgentBeforeEditingIsPossible() = runTest {
        var opened = false
        val ports = object : FirstAgentPorts by Fake() {
            override suspend fun create(name: String, model: SetUpModel, onDevice: Boolean, committing: () -> Unit): AgentId {
                committing()
                error("lost reply")
            }
            override suspend fun pendingChat() = AgentId("saved")
            override suspend fun openChat(id: AgentId) { opened = id == AgentId("saved") }
        }
        val setup = FirstAgentJourney(ports) {}
        setup.local()
        setup.select(SetUpModel("local", "Test", 0, SetUpModel.State.Ready))
        setup.submit()
        assertTrue(opened)
        assertEquals(Page.FINISHED, setup.draft.value.page)
    }

    @Test
    fun unreachableRosterPreventsEditingAnUnconfirmedWrite() = runTest {
        val ports = object : FirstAgentPorts by Fake() {
            override suspend fun create(name: String, model: SetUpModel, onDevice: Boolean, committing: () -> Unit): AgentId {
                committing()
                error("lost reply")
            }
            override suspend fun pendingChat(): AgentId? = error("offline")
        }
        val setup = FirstAgentJourney(ports) {}
        setup.local()
        setup.select(SetUpModel("local", "Test", 0, SetUpModel.State.Ready))
        setup.submit()
        setup.rename("Changed")
        setup.back()
        assertEquals(Page.NAME, setup.draft.value.page)
        assertEquals("Atlas", setup.draft.value.name)
        assertFalse(setup.busy.value)
    }

    @Test
    fun createDuringBackCleanupLeavesNameEditable() = runTest {
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val ports = object : FirstAgentPorts by Fake() {
            override suspend fun create(name: String, model: SetUpModel, onDevice: Boolean, committing: () -> Unit): AgentId {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
        }
        val setup = FirstAgentJourney(ports) {}
        setup.local()
        setup.select(SetUpModel("local", "Test", 0, SetUpModel.State.Ready))
        val saving = launch { setup.submit() }
        entered.await()
        setup.back()
        setup.submit()
        release.complete(Unit)
        saving.join()
        assertEquals(Page.NAME, setup.draft.value.page)
        assertFalse(setup.busy.value)
    }

    @Test
    fun incomingLinkWaitsForCommitAndActivationWinsEvenIfPageChanges() = runTest {
        val waiting = FirstOpenJourneyTest.Ports("pending")
        val fake = Fake().apply { connected = true; opens = 1 }
        val ports = object : FirstOpenPorts by waiting { override val firstAgent = fake }
        val journey = FirstOpenJourney(ports)
        journey.send(FirstOpenEvent.SetUpHere)
        journey.setUpHere()
        val agent = checkNotNull(journey.agent)
        agent.connected("p")
        agent.select(agent.models.value.single())
        agent.rename("Nova")
        val saving = launch { agent.submit() }
        yield()
        assertTrue(agent.draft.value.committing)
        journey.takePendingLink()
        assertFalse(waiting.pendingTaken)
        assertEquals(FirstOpenStep.BuildAgent, journey.step.value)
        journey.send(FirstOpenEvent.PasteInstead)
        saving.join()
        assertEquals(FirstOpenStep.Done, journey.step.value)
    }

    @Test
    fun terminalOnlyAndUnusableProvidersAreNotListed() = runTest {
        val fake = Fake()
        val ports = object : FirstAgentPorts by fake {
            override suspend fun providers() = listOf(
                fake.provider,
                fake.provider.copy(id = "unavailable", authMethods = emptyList()),
                fake.provider.copy(id = "terminal", isOauth = true),
            )
        }
        val journey = FirstAgentJourney(ports) {}
        journey.listProviders()
        assertEquals(listOf(fake.provider), journey.providers.value)
        assertTrue(journey.draft.value.moreProviders)
    }

    @Test
    fun backCancelsDiscoveryAndReleasesBusyState() = runTest {
        val ports = object : FirstAgentPorts by Fake() {
            override suspend fun providers(): List<ConnectableProvider> = awaitCancellation()
        }
        val journey = FirstAgentJourney(ports) {}
        val waiting = launch { journey.listProviders() }
        yield()
        assertTrue(journey.busy.value)
        journey.back()
        waiting.join()
        assertFalse(journey.busy.value)
        assertEquals(Page.SOURCE, journey.draft.value.page)
    }

    @Test
    fun failedRestoreCanGoHomeWithoutCreatingAgain() = runTest {
        val ports = Fake()
        var done = false
        val journey = FirstAgentJourney(ports) { done = true }
        journey.restore(AgentId("a"))
        assertEquals(Failure.OPEN, journey.draft.value.failure)
        journey.goHome()
        assertTrue(done)
        assertEquals(0, ports.creates)
        assertEquals(1, ports.opens)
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
