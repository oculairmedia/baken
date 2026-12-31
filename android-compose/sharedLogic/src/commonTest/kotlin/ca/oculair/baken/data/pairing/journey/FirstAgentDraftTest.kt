package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.journey.agent.SetupFailure as Failure
import ca.oculair.baken.data.pairing.journey.agent.SetupPage as Page
import ca.oculair.baken.data.model.AgentId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FirstAgentDraftTest {
    private val model = SetUpModel("p/m", "Model", 0, SetUpModel.State.Ready)

    @Test
    fun backKeepsChoicesAndReturnsToTheRightSource() {
        val providers = FirstAgentDraft(Page.PROVIDERS)
        val models = providers.modelsFrom("p")
        val named = models.select(model).copy(name = "Vega")
        assertEquals(models.copy(model = model, name = "Vega"), named.back())
        assertEquals(providers.page, named.back().back().page)
        assertEquals(Page.SOURCE, providers.back().page)
        assertEquals(Page.SOURCE, providers.modelsFrom(null).back().page)
        assertEquals(models, models.select(model.copy(state = SetUpModel.State.NotDownloaded)))
        assertNull(named.copy(name = " ").submitting())
        val saving = checkNotNull(named.submitting())
        assertNull(saving.submitting())
        assertEquals(saving, saving.back())
        val retry = named.copy(created = AgentId("a"), failure = Failure.OPEN)
        assertEquals(retry, retry.back())
        assertEquals(retry.created, retry.submitting()?.created)
    }
}
