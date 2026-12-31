package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.journey.agent.SetupPage
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** An asset copy does not yield to cancellation until it has finished writing the project. */
class FirstAgentReadRaceTest {
    private class BlockingCatalog(
        private val fake: FirstAgentJourneyTest.Fake = FirstAgentJourneyTest.Fake(),
    ) : FirstAgentPorts by fake {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var reads = 0
        var overlapping = false
        private var copying = false

        override suspend fun providers(): List<ConnectableProvider> {
            if (copying) overlapping = true
            if (++reads == 1) {
                copying = true
                try {
                    withContext(Dispatchers.IO) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                } finally {
                    copying = false
                }
            }
            return fake.providers()
        }

        override suspend fun models(provider: String): List<SetUpModel> {
            if (copying) overlapping = true
            return listOf(SetUpModel("p/m", "Model", 0, SetUpModel.State.Ready))
        }
    }

    @Test fun backThenReopenWaitsForTheCopyAndLoadsOnce() = exercise(SetupPage.PROVIDERS)
    @Test fun secondBackCancelsTheQueuedRead() = exercise(SetupPage.SOURCE)
    @Test fun backThenModelsSupersedesQueuedDiscovery() = exercise(SetupPage.MODELS)

    private fun exercise(destination: SetupPage) = runBlocking {
        val ports = BlockingCatalog()
        val agent = FirstAgentJourney(ports) {}
        val first = launch(start = CoroutineStart.UNDISPATCHED) { agent.listProviders() }
        try {
            assertTrue(ports.entered.await(10, TimeUnit.SECONDS))
            agent.back()
            val replacement = launch(start = CoroutineStart.UNDISPATCHED) { agent.listProviders() }
            assertTrue(replacement.isActive)
            if (destination != SetupPage.PROVIDERS) agent.back()
            if (destination == SetupPage.MODELS) launch(start = CoroutineStart.UNDISPATCHED) { agent.connected("p") }
            assertTrue(agent.busy.value)
            assertEquals(1, ports.reads)
        } finally {
            ports.release.countDown()
        }
        first.join()
        coroutineContext[kotlinx.coroutines.Job]?.children?.toList()?.forEach { it.join() }
        assertFalse(ports.overlapping)
        assertFalse(agent.busy.value)
        assertNull(agent.draft.value.failure)
        assertEquals(destination, agent.draft.value.page)
        assertEquals(if (destination == SetupPage.PROVIDERS) 2 else 1, ports.reads)
        assertEquals(destination == SetupPage.PROVIDERS, agent.providers.value.isNotEmpty())
        assertEquals(destination == SetupPage.MODELS, agent.models.value.isNotEmpty())
    }
}
