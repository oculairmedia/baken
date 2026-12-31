package ca.oculair.baken.data.pairing.journey.provision

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.pairing.journey.SetUpModel
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class FirstAgentJournalTest {
    @Test
    fun interruptedCreationReconcilesTheIntentBeforeSendingAgain() = runTest {
        val dir = Files.createTempDirectory("first-agent").toFile()
        try {
            val file = dir.resolve("receipt.json")
            val model = SetUpModel("p/m", "Model", 0, SetUpModel.State.Ready)
            val agents = mutableListOf(buildJsonObject { put("id", "existing"); put("name", "Atlas") })
            val journal = FirstAgentJournal(file)
            assertFailsWith<IllegalStateException> {
                journal.create("Atlas", model, false, { JsonArray(agents) }) { intent ->
                    assertEquals(intent, journal.read())
                    agents += buildJsonObject {
                        put("id", "new")
                        put("name", "Atlas")
                        put("metadata", JsonObject(checkNotNull(intent.params(model.id).metadata)))
                    }
                    error("response lost after create")
                }
            }
            val restarted = FirstAgentJournal(file)
            val id = restarted.create("Atlas", model, false, { JsonArray(agents) }) { error("duplicate create") }
            assertEquals(AgentId("new"), id)
            assertEquals("new", restarted.read()?.id)
        } finally {
            dir.deleteRecursively()
        }
    }
}
