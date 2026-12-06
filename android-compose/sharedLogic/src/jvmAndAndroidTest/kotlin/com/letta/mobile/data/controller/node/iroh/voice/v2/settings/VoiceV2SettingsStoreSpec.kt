package com.letta.mobile.data.controller.node.iroh.voice.v2.settings

import com.letta.mobile.data.controller.node.iroh.errors.AdminRpcClientError
import com.letta.mobile.data.voice.host.v2.HostVoiceV2SettingsWrite
import com.letta.mobile.data.voice.host.v2.WakeAssignment
import com.letta.mobile.data.voice.host.v2.WakeCatalogEntry
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceAgentId
import com.letta.mobile.data.voice.host.v2.base.WakeModelId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.nio.file.Files
import java.nio.file.Path

private val AGENT_A = VoiceAgentId("agent-a")
private val AGENT_B = VoiceAgentId("agent-b")

/** A catalog of fixed models, for the store's validation. */
private class FixedCatalog(models: List<WakeModelId>) : WakeCatalogSource {
    private val entries = models.map {
        WakeCatalogEntry(it, it.value, "0".repeat(64), sizeBytes = 4, defaultSensitivity = 0.5f, licence = "Test", devOnly = false)
    }

    override fun entries(): List<WakeCatalogEntry> = entries

    override fun slice(phrase: WakeModelId, offset: Long, limit: Int): WakeAssetSlice? = null
}

private val MODELS = (0 until 10).map { WakeModelId("wake_$it") }

private fun withStore(body: suspend (VoiceV2SettingsStore, Path) -> Unit): suspend () -> Unit = {
    val dir = Files.createTempDirectory("voice-v2-settings")
    try {
        body(VoiceV2SettingsStore(dir.resolve("voice-v2-settings.json"), FixedCatalog(MODELS)), dir)
    } finally {
        dir.toFile().deleteRecursively()
    }
}

private suspend fun refusal(block: suspend () -> Unit): String = shouldThrow<AdminRpcClientError> { block() }.message.orEmpty()

private fun route(model: Int, agent: VoiceAgentId) = WakeAssignment(agent, MODELS[model])

/** The laws of the host's v2 settings store. */
internal class VoiceV2SettingsStoreSpec : FunSpec({
    test("a fresh store holds empty settings at the initial revision") {
        withStore { store, _ ->
            val settings = store.get()
            settings.primaryAgentId shouldBe null
            settings.wakeAssignments shouldBe emptyList()
            settings.revision.value shouldBe "initial"
        }()
    }
    test("a write is read back, takes a new revision and records the catalog revision") {
        withStore { store, _ ->
            val written = store.set(HostVoiceV2SettingsWrite(primaryAgentId = AGENT_A, wakeAssignments = listOf(route(0, AGENT_A))))
            written.revision.value shouldNotBe "initial"
            written.catalogRevision shouldBe store.catalog().revision
            store.get() shouldBe written
        }()
    }
    test("one phrase maps to at most one agent and an agent has at most one phrase") {
        withStore { store, _ ->
            refusal { store.set(HostVoiceV2SettingsWrite(wakeAssignments = listOf(route(0, AGENT_A), route(0, AGENT_B)))) } shouldBe
                "voice.invalid_request"
            refusal { store.set(HostVoiceV2SettingsWrite(wakeAssignments = listOf(route(0, AGENT_A), route(1, AGENT_A)))) } shouldBe
                "voice.invalid_request"
        }()
    }
    test("a model outside the catalog, too many phrases, or a primary both set and cleared is refused and changes nothing") {
        withStore { store, _ ->
            val before = store.get()
            val unknown = listOf(WakeAssignment(AGENT_A, WakeModelId("unknown")))
            refusal { store.set(HostVoiceV2SettingsWrite(wakeAssignments = unknown)) } shouldBe "voice.invalid_request"
            val many = (0..HostVoiceV2Wire.MAX_WAKE_ASSIGNMENTS).map { route(it, VoiceAgentId("agent-$it")) }
            refusal { store.set(HostVoiceV2SettingsWrite(wakeAssignments = many)) } shouldBe "voice.invalid_request"
            refusal { store.set(HostVoiceV2SettingsWrite(primaryAgentId = AGENT_A, clearPrimaryAgent = true)) } shouldBe
                "voice.invalid_request"
            store.get() shouldBe before
        }()
    }
    test("a stale revision conflicts and the current one succeeds") {
        withStore { store, _ ->
            val first = store.set(HostVoiceV2SettingsWrite(primaryAgentId = AGENT_A))
            store.set(HostVoiceV2SettingsWrite(primaryAgentId = AGENT_B, expectedRevision = first.revision))
            refusal { store.set(HostVoiceV2SettingsWrite(primaryAgentId = AGENT_A, expectedRevision = first.revision)) } shouldBe
                "voice.revision_conflict"
            store.get().primaryAgentId shouldBe AGENT_B
        }()
    }
    test("absent fields are unchanged and the primary agent can be cleared") {
        withStore { store, _ ->
            store.set(HostVoiceV2SettingsWrite(primaryAgentId = AGENT_A, wakeAssignments = listOf(route(0, AGENT_A))))
            store.set(HostVoiceV2SettingsWrite(clearPrimaryAgent = true))
            val settings = store.get()
            settings.primaryAgentId shouldBe null
            settings.wakeAssignments shouldBe listOf(route(0, AGENT_A))
        }()
    }
    test("settings survive reopening the file, and a corrupt file reads as the initial settings") {
        withStore { store, dir ->
            val written = store.set(HostVoiceV2SettingsWrite(primaryAgentId = AGENT_A))
            VoiceV2SettingsStore(dir.resolve("voice-v2-settings.json"), FixedCatalog(MODELS)).get() shouldBe written
            Files.writeString(dir.resolve("voice-v2-settings.json"), "{not json")
            VoiceV2SettingsStore(dir.resolve("voice-v2-settings.json"), FixedCatalog(MODELS)).get().revision.value shouldBe "initial"
        }()
    }
})
