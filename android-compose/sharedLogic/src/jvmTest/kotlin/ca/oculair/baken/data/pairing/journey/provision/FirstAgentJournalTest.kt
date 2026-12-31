package ca.oculair.baken.data.pairing.journey.provision

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.CompactAgentProfile
import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class FirstAgentJournalTest {
    @Test
    fun onlyDeviceAgentsAreCompactAndRemainRecoverable() {
        val receipt = FirstAgentReceipt("key", "Atlas", "device", true)
        val params = receipt.params("handle")
        assertEquals(listOf("baken:first-setup:key", CompactAgentProfile.TAG), params.tags?.toList())
        assertEquals(CompactAgentProfile.SYSTEM_PROMPT, params.system)
        assertEquals(false, params.includeBaseTools)
        assertEquals(null, params.tools)
        assertEquals(null, params.toolIds)
        val provider = receipt.copy(local = false).params("handle")
        assertEquals(listOf("baken:first-setup:key"), provider.tags?.toList())
        assertEquals(null, provider.system)
    }

    @Test
    fun homeDoesNotRequireTheMissingDeviceFileAfterRestore() = runTest {
        val dir = Files.createTempDirectory("deleted-model").toFile()
        val host = LocalAppServerHost({ _, _, _ -> error("no launch") }, { error("no launch") }, { false }, backgroundScope)
        try {
            val journal = FirstAgentJournal(dir.resolve("setup-agent.json"))
            val model = SetUpModel("local/file", "Model", 0, SetUpModel.State.Ready)
            val id = journal.create(SetupRequest("Atlas", model, true), { JsonArray(emptyList()) }) { AgentId("existing") }
            var home: AgentId? = null
            val setup = LocalFirstAgent(host, { dir }, dir.resolve("setup-provider"), { _, _ -> error("deleted") }) { agent, chat ->
                assertEquals(null, chat)
                home = agent
            }
            assertEquals(id, setup.pendingChat())
            assertFailsWith<IllegalStateException> { setup.openChat(id) }
            setup.goHome(id)
            assertEquals(id, home)
            assertEquals(null, journal.read())
        } finally {
            host.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun malformedOrOutdatedStateIsSetAsideAndTheIntentStillRecoversATaggedAgent() = runTest {
        val dir = Files.createTempDirectory("damaged-setup").toFile()
        try {
            val file = dir.resolve("receipt.json")
            val provider = dir.resolve("setup-provider")
            val journal = FirstAgentJournal(file)
            for (bad in listOf("", "{", "{\"unexpected\":true}", "{\"version\":0}")) {
                file.writeText(bad)
                provider.writeText(bad)
                assertEquals(null, journal.read())
                assertEquals(null, provider.setupProvider())
                assertEquals(false, file.exists() || provider.exists())
            }
            val model = SetUpModel("p/m", "Model", 0, SetUpModel.State.Ready)
            journal.create(SetupRequest("Atlas", model, false), { JsonArray(emptyList()) }) { AgentId("created") }
            val tag = checkNotNull(journal.read()?.params(model.id)?.tags).single()
            file.writeText("broken")
            val recovered = journal.resume {
                JsonArray(listOf(buildJsonObject {
                    put("id", "created")
                    put("tags", JsonArray(listOf(JsonPrimitive(tag))))
                }))
            }
            assertEquals(AgentId("created"), recovered)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun retryAfterARefusedModelUsesTheNewChoiceAndOriginalKey() = runTest {
        val dir = Files.createTempDirectory("new-choice").toFile()
        try {
            val file = dir.resolve("setup-agent.json")
            val first = FirstAgentJournal(file)
            val model = SetUpModel("x", "Model", 0, SetUpModel.State.Ready)
            val old = SetupRequest("Atlas", model, false)
            assertFailsWith<IllegalStateException> {
                first.create(old, { JsonArray(emptyList()) }) { error("unknown model x") }
            }
            val key = checkNotNull(first.read()).key
            val changed = SetupRequest("Ada", model.copy(id = "y"), true)
            val id = FirstAgentJournal(file).create(changed, { JsonArray(emptyList()) }) { intent ->
                assertEquals(key, intent.key)
                assertEquals("Ada", intent.name)
                assertEquals("y", intent.model)
                assertEquals(true, intent.local)
                AgentId("created")
            }
            assertEquals("created", id.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun interruptedCreationReconcilesTheIntentBeforeSendingAgain() = runTest {
        val dir = Files.createTempDirectory("first-agent").toFile()
        try {
            val file = dir.resolve("receipt.json")
            val model = SetUpModel("p/m", "Model", 0, SetUpModel.State.Ready)
            val agents = mutableListOf(buildJsonObject { put("id", "existing"); put("name", "Atlas") })
            val journal = FirstAgentJournal(file)
            var stored = ""
            assertFailsWith<IllegalStateException> {
                journal.create(SetupRequest("Atlas", model, false), { JsonArray(agents) }) { intent ->
                    assertEquals(intent, journal.read())
                    stored = checkNotNull(intent.params(model.id).tags).single()
                    error("response lost before completion")
                }
            }
            agents += buildJsonObject { put("id", "unrelated"); put("name", "Atlas") }
            assertFailsWith<IllegalStateException> {
                val changes = SetupRequest("Changed", model.copy(id = "p/other"), true)
                journal.create(changes, { JsonArray(agents) }) { retry ->
                    assertEquals(listOf(stored, CompactAgentProfile.TAG), retry.params(model.id).tags?.toList())
                    assertEquals(changes.model.id, retry.model)
                    assertEquals(changes.name, retry.name)
                    error("still waiting")
                }
            }
            agents += buildJsonObject {
                put("id", "new")
                put("name", "Atlas")
                put("tags", JsonArray(listOf(JsonPrimitive(stored))))
            }
            val restarted = FirstAgentJournal(file)
            val id = restarted.create(SetupRequest("Atlas", model, false), { JsonArray(agents) }) { error("duplicate create") }
            assertEquals(AgentId("new"), id)
            assertEquals("new", restarted.read()?.id)
        } finally {
            dir.deleteRecursively()
        }
    }
}
