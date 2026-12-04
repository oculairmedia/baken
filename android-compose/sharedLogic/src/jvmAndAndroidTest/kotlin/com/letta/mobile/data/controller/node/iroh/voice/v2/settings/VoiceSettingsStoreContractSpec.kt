package com.letta.mobile.data.controller.node.iroh.voice.v2.settings

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.host.v2.HostVoiceSettings
import com.letta.mobile.data.voice.host.v2.HostVoiceSettingsCommand
import com.letta.mobile.data.voice.host.v2.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.WakeAssignment
import com.letta.mobile.data.voice.host.v2.WakeCatalogEntry
import com.letta.mobile.data.voice.host.v2.WakePhraseId
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotBeBlank
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking

/**
 * A settings store under test with the phrases its catalog knows (at least three, distinct) and one it does not.
 */
internal class SettingsUnderTest(
    /** The store. */
    val store: VoiceSettingsStore,
    /** Phrases in the store's catalog, at least three. */
    val known: List<WakePhraseId>,
    /** A well-formed phrase that is not in the catalog. */
    val unknown: WakePhraseId,
    /** Releases what the store holds (a temp directory). */
    val cleanup: () -> Unit = {},
)

internal val AGENT_A = AgentId("agent-a")
internal val AGENT_B = AgentId("agent-b")

/** The subject of [VoiceSettingsStoreContractSpec]. */
internal fun settingsSubject(name: String, build: () -> SettingsUnderTest): ContractSubject<SettingsUnderTest> =
    ContractSubject(name = name, create = { build() }, dispose = { it.cleanup() })

/**
 * The laws every [VoiceSettingsStore] satisfies: one phrase maps to at most one agent, only catalogued phrases
 * are accepted, every write takes a new revision and an old revision never matches newer settings, and a refused
 * write changes nothing. A new store (or persistence) inherits all of them with a one-line subclass.
 */
internal abstract class VoiceSettingsStoreContractSpec(
    subject: ContractSubject<SettingsUnderTest>,
) : ContractSpec<SettingsUnderTest>(subject, { settingsLaws() })

private suspend fun SettingsUnderTest.refusal(command: HostVoiceSettingsCommand): HostVoiceV2ErrorCode =
    shouldThrow<VoiceV2Refusal> { store.write(command) }.code

private fun route(phrase: WakePhraseId, agent: AgentId) = WakeAssignment(phrase, agent)

private fun ContractScope<SettingsUnderTest>.settingsLaws() {
    law("a fresh store holds empty settings at a named revision") {
        val status = store.status()
        status.settings shouldBe HostVoiceSettings()
        status.revision.shouldNotBeBlank()
    }
    law("a write is read back exactly and takes a new revision") {
        val before = store.status().revision
        val settings = HostVoiceSettings(AGENT_A, listOf(route(known[0], AGENT_A), route(known[1], AGENT_B)))
        val written = store.write(HostVoiceSettingsCommand(settings))
        written.revision shouldNotBe before
        store.status().settings.agentFor(known[0]) shouldBe AGENT_A
        store.status().settings.agentFor(known[1]) shouldBe AGENT_B
        store.status().settings.primaryAgentId shouldBe AGENT_A
        store.status().revision shouldBe written.revision
    }
    law("one phrase maps to at most one agent") {
        val twice = HostVoiceSettings(assignments = listOf(route(known[0], AGENT_A), route(known[0], AGENT_B)))
        refusal(HostVoiceSettingsCommand(twice)) shouldBe HostVoiceV2ErrorCode.INVALID_REQUEST
    }
    law("an agent may own several phrases") {
        store.write(HostVoiceSettingsCommand(HostVoiceSettings(assignments = listOf(route(known[0], AGENT_A), route(known[1], AGENT_A)))))
        store.status().settings.phrasesOf(AGENT_A).toSet() shouldBe setOf(known[0], known[1])
    }
    law("a phrase outside the catalog is refused") {
        refusal(HostVoiceSettingsCommand(HostVoiceSettings(assignments = listOf(route(unknown, AGENT_A))))) shouldBe HostVoiceV2ErrorCode.INVALID_REQUEST
    }
    law("a phrase that is not a valid id is refused") {
        val bad = WakePhraseId("Not A Phrase!")
        refusal(HostVoiceSettingsCommand(HostVoiceSettings(assignments = listOf(route(bad, AGENT_A))))) shouldBe HostVoiceV2ErrorCode.INVALID_REQUEST
    }
    law("a blank agent id is refused") {
        refusal(HostVoiceSettingsCommand(HostVoiceSettings(primaryAgentId = AgentId(" ")))) shouldBe HostVoiceV2ErrorCode.INVALID_REQUEST
    }
    law("a refused write changes nothing") {
        store.write(HostVoiceSettingsCommand(HostVoiceSettings(AGENT_A, listOf(route(known[0], AGENT_A)))))
        val before = store.status()
        refusal(HostVoiceSettingsCommand(HostVoiceSettings(assignments = listOf(route(unknown, AGENT_B))))) shouldBe HostVoiceV2ErrorCode.INVALID_REQUEST
        store.status() shouldBe before
    }
    law("a write naming a stale revision conflicts and one naming the current revision succeeds") {
        val first = store.write(HostVoiceSettingsCommand(HostVoiceSettings(AGENT_A)))
        store.write(HostVoiceSettingsCommand(HostVoiceSettings(AGENT_B), expectedRevision = first.revision))
        refusal(HostVoiceSettingsCommand(HostVoiceSettings(AGENT_A), expectedRevision = first.revision)) shouldBe HostVoiceV2ErrorCode.REVISION_CONFLICT
        store.status().settings.primaryAgentId shouldBe AGENT_B
    }
    law("a revision never repeats, so an old one never matches newer settings") {
        val seen = mutableSetOf(store.status().revision)
        repeat(REPEATS) { index ->
            val revision = store.write(HostVoiceSettingsCommand(HostVoiceSettings(AgentId("agent-$index")))).revision
            seen.add(revision) shouldBe true
        }
    }
    law("the same routes in another order store as equal settings") {
        val one = listOf(route(known[0], AGENT_A), route(known[1], AGENT_B), route(known[2], AGENT_A))
        store.write(HostVoiceSettingsCommand(HostVoiceSettings(assignments = one)))
        val forward = store.status().settings
        store.write(HostVoiceSettingsCommand(HostVoiceSettings(assignments = one.reversed())))
        store.status().settings shouldBe forward
    }
    law("the primary agent can be cleared") {
        store.write(HostVoiceSettingsCommand(HostVoiceSettings(AGENT_A)))
        store.write(HostVoiceSettingsCommand(HostVoiceSettings()))
        store.status().settings.primaryAgentId shouldBe null
    }
}

private const val REPEATS = 5

/** A catalog of fixed phrases, for stores under test. */
internal class FakeWakeCatalog(phrases: List<WakePhraseId>) : WakeCatalogSource {
    private val entries = phrases.map {
        WakeCatalogEntry(it, display = it.value, file = "${it.value}.onnx", size = 4, sha256 = "0".repeat(DIGEST))
    }

    override fun entries(): List<WakeCatalogEntry> = entries

    override fun slice(phrase: WakePhraseId, offset: Long, limit: Int): WakeAssetSlice? = null

    private companion object {
        const val DIGEST = 64
    }
}

internal val KNOWN_PHRASES: List<WakePhraseId> = listOf("hey_alba", "okay_computer", "hello_there", "hey_agent").map(::WakePhraseId)
internal val UNKNOWN_PHRASE: WakePhraseId = WakePhraseId("not_in_catalog")

/** The store over in-memory persistence: the first subject. */
internal class InMemoryVoiceSettingsStoreContractSpec : VoiceSettingsStoreContractSpec(
    settingsSubject("PersistentVoiceSettingsStore(in-memory)") {
        SettingsUnderTest(
            PersistentVoiceSettingsStore(InMemoryVoiceSettingsPersistence(), FakeWakeCatalog(KNOWN_PHRASES)),
            KNOWN_PHRASES,
            UNKNOWN_PHRASE,
        )
    },
)

/** The store over the settings file, as the host runs it. */
internal class FileVoiceSettingsStoreContractSpec : VoiceSettingsStoreContractSpec(
    settingsSubject("PersistentVoiceSettingsStore(file)") {
        val dir: Path = Files.createTempDirectory("voice-settings")
        SettingsUnderTest(
            PersistentVoiceSettingsStore(FileVoiceSettingsPersistence(dir.resolve("voice-settings.json")), FakeWakeCatalog(KNOWN_PHRASES)),
            KNOWN_PHRASES,
            UNKNOWN_PHRASE,
            cleanup = { dir.toFile().deleteRecursively() },
        )
    },
)

/** Settings written by one store are read by a new one over the same file, and the revision keeps counting. */
internal class VoiceSettingsPersistenceTest : io.kotest.core.spec.style.FunSpec({
    test("settings and the revision survive reopening the file") {
        val dir = Files.createTempDirectory("voice-settings-reopen")
        try {
            val file = dir.resolve("voice-settings.json")
            val catalog = FakeWakeCatalog(KNOWN_PHRASES)
            val first = PersistentVoiceSettingsStore(FileVoiceSettingsPersistence(file), catalog)
            val written = runBlocking { first.write(HostVoiceSettingsCommand(HostVoiceSettings(AGENT_A, listOf(route(KNOWN_PHRASES[0], AGENT_B))))) }
            val reopened = PersistentVoiceSettingsStore(FileVoiceSettingsPersistence(file), catalog)
            val status = runBlocking { reopened.status() }
            status shouldBe written
            val next = runBlocking { reopened.write(HostVoiceSettingsCommand(HostVoiceSettings())) }
            next.revision shouldNotBe written.revision
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
    test("a corrupt settings file reads as empty settings rather than failing") {
        val dir = Files.createTempDirectory("voice-settings-corrupt")
        try {
            val file = dir.resolve("voice-settings.json")
            Files.writeString(file, "{not json")
            val store = PersistentVoiceSettingsStore(FileVoiceSettingsPersistence(file), FakeWakeCatalog(KNOWN_PHRASES))
            runBlocking { store.status() }.settings shouldBe HostVoiceSettings()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
    test("more routes than the limit are refused") {
        val phrases = (0 until 70).map { WakePhraseId("phrase_$it") }
        val store = PersistentVoiceSettingsStore(InMemoryVoiceSettingsPersistence(), FakeWakeCatalog(phrases))
        val code = runBlocking { shouldThrow<VoiceV2Refusal> { store.write(HostVoiceSettingsCommand(HostVoiceSettings(assignments = phrases.map { route(it, AGENT_A) }))) } }.code
        code shouldBe HostVoiceV2ErrorCode.INVALID_REQUEST
    }
})
