package ca.oculair.baken.data.secrets.keystore

import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import ca.oculair.baken.data.controller.node.iroh.secrets.SecretRouteAnswer
import ca.oculair.baken.data.controller.node.iroh.secrets.SecretRequestRoute
import ca.oculair.baken.data.controller.node.iroh.secrets.SecretRequestHandlers
import ca.oculair.baken.data.controller.node.iroh.secrets.SecretRequestCaller
import ca.oculair.baken.data.controller.node.iroh.secrets.HUMAN as OWNER
import ca.oculair.baken.data.secrets.host.HUMAN
import ca.oculair.baken.data.secrets.host.SecretItemScope
import ca.oculair.baken.data.secrets.host.SecretRandomSource
import ca.oculair.baken.data.secrets.host.SecretRequestPolicy
import ca.oculair.baken.data.secrets.host.SecretRequestService
import ca.oculair.baken.data.secrets.host.SecretRequestSettings
import ca.oculair.baken.data.secrets.host.SecretServiceResult
import ca.oculair.baken.data.secrets.host.TestClock
import ca.oculair.baken.data.secrets.journal.FileSecretRequestJournal
import ca.oculair.baken.data.secrets.request.AgentSecretRequest
import ca.oculair.baken.data.secrets.request.RequestingAgent
import ca.oculair.baken.data.secrets.request.SecretFailureReason
import ca.oculair.baken.data.secrets.request.SecretPurpose
import ca.oculair.baken.data.secrets.request.SecretRequestId
import ca.oculair.baken.data.secrets.request.SecretRequestReceipt
import ca.oculair.baken.data.secrets.request.SecretReceiptStatus
import ca.oculair.baken.data.secrets.request.SecretRequestTestData
import ca.oculair.baken.data.secrets.request.VaultFieldName
import ca.oculair.baken.data.secrets.request.VaultItemName
import ca.oculair.baken.data.secrets.SecretValue as VaultValue
import ca.oculair.baken.plugin.keystore.SecretValue
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.TelemetryRecorder
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * The secret request service end to end over the App Server's per-agent secret store: what a
 * person types for one of their agents lands in that agent's store under the name normalized from
 * the item, an existing value is replaced only when the request said so when it was made, a name
 * that stays invalid opens no request at all, and a failed read-back undoes the write. The value
 * (`fake-value-123`) appears in no log line, no journal byte and no receipt.
 */
class AgentStoreSecretRequestTest {
    private val directory: Path = Files.createTempDirectory("agent-store-secret")
    private val recorder = TelemetryRecorder()
    private lateinit var recording: AutoCloseable
    private val printed = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err
    private val store = FakeAgentSecretsStore()

    private val agent = RequestingAgent(SecretRequestTestData.AGENT)

    @BeforeTest
    fun capture() {
        recording = Telemetry.installRecorder(recorder)
        System.setOut(PrintStream(printed, true))
        System.setErr(PrintStream(printed, true))
    }

    @AfterTest
    fun release() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        recording.close()
        directory.toFile().deleteRecursively()
    }

    private var journals = 0

    /** The real service over a real journal file and the fake App Server store. */
    private fun service(provider: AgentStoreKeystoreProvider = AgentStoreKeystoreProvider(store)) = SecretRequestService(
        FileSecretRequestJournal(directory.resolve("journal-${journals++}.json")),
        provider,
        SecretRequestSettings(
            policy = SecretRequestPolicy(itemScope = SecretItemScope.PerAgent),
            clock = TestClock(),
            random = Counting(),
            keystoreDeadline = Duration.INFINITE,
            writeLockWait = Duration.INFINITE,
        ),
    )

    private fun request(key: String = NAME): AgentSecretRequest = AgentSecretRequest(
        SecretPurpose("Owner initiated"),
        VaultItemName("agents/${agent.agentId.value}/$key"),
        VaultFieldName(FIELD),
    )

    /** Creates a request for [key] by [requester] and answers its id. */
    private suspend fun pending(service: SecretRequestService, key: String = NAME, requester: RequestingAgent = agent): SecretRequestId =
        (service.request(requester, request(key)) as SecretServiceResult.Ok).value.requestId

    private suspend fun SecretRequestService.save(id: SecretRequestId, text: String = FAKE_VALUE): SecretRequestReceipt {
        val value = SecretValue.ofBytes(text.encodeToByteArray())
        return (submit(HUMAN, id, value) as SecretServiceResult.Ok).value
    }

    @Test
    fun aNewNameIsCreatedInTheAgentsStoreAndTheReceiptNamesIt() = runTest {
        val service = service()
        val id = pending(service)
        val receipt = service.save(id)

        assertEquals(SecretReceiptStatus.SAVED, receipt.status)
        assertEquals("agents/${agent.agentId.value}/$NAME", receipt.itemId.value)
        assertEquals(FIELD, receipt.fieldName.value)
        assertEquals(FAKE_VALUE, store.stored(agent.agentId.value, NAME.uppercase()), "the agent finds it as $NAME")
        assertNull(receipt.reason, "a saved receipt gives no reason")
        assertFalse(receipt.toString().contains(FAKE_VALUE), "the receipt never carries the value")
    }

    @Test
    fun anExistingNameIsReplacedOnlyWhenTheRequestSaidSo() = runTest {
        val service = service()
        store.seed(agent.agentId.value, NAME.uppercase(), "old-value")
        val replace = pending(service)
        assertEquals(SecretReceiptStatus.SAVED, service.save(replace).status, "the person was told it replaces a value")
        assertEquals(FAKE_VALUE, store.stored(agent.agentId.value, NAME.uppercase()))

        val other = service()
        val slotAppearedAfterTheRequest = pending(other, "second_key")
        store.seed(agent.agentId.value, "SECOND_KEY", "appeared-later")
        val refused = other.save(slotAppearedAfterTheRequest)

        assertEquals(SecretReceiptStatus.FAILED, refused.status)
        assertEquals(SecretFailureReason.TARGET_CHANGED, refused.reason)
        assertEquals("appeared-later", store.stored(agent.agentId.value, "SECOND_KEY"), "nothing was replaced")
    }

    @Test
    fun aNameThatStaysInvalidOpensNoRequest() = runTest {
        val service = service()
        val refused = service.request(agent, request(key = "not a name"))

        assertIs<SecretServiceResult.Refused>(refused)
        assertEquals(0, store.writes.get())
        assertTrue(store.calls.isEmpty(), "the store was never asked anything")
    }

    @Test
    fun aFailedReadBackUndoesTheWriteSoNothingNewIsLeft() = runTest {
        val lying = LyingStore()
        val service = service(AgentStoreKeystoreProvider(lying))
        val id = pending(service)
        val receipt = service.save(id)

        assertEquals(SecretReceiptStatus.FAILED, receipt.status)
        assertEquals(SecretFailureReason.VERIFY_FAILED, receipt.reason)
        assertTrue(lying.keys(agent.agentId.value).isEmpty(), "the created slot was removed again")
    }

    @Test
    fun aKeyThePersonGivesLandsInTheAgentsStore() = runTest {
        val service = service()
        val handlers = SecretRequestHandlers(service)
        val human = SecretRequestCaller.Connection(OWNER)
        suspend fun call(route: SecretRequestRoute, params: JsonObject) = handlers.handle(route, params, human, "test")
        val params = JsonObject(mapOf("agentId" to JsonPrimitive(agent.agentId.value), "fieldName" to JsonPrimitive("fake_key")))
        val given = assertIs<SecretRouteAnswer.Ok>(call(SecretRequestRoute.GIVE, params))
        val id = SecretRequestId(given.result.jsonObject.getValue("requestId").jsonPrimitive.content)
        assertEquals(SecretReceiptStatus.SAVED, service.save(id).status)
        assertEquals(FAKE_VALUE, store.stored(agent.agentId.value, "FAKE_KEY"), "the agent uses it as FAKE_KEY")
        val invalid = JsonObject(params + ("fieldName" to JsonPrimitive("not a name")))
        assertIs<SecretRouteAnswer.Refused>(call(SecretRequestRoute.GIVE, invalid))
    }

    @Test
    fun aCancelledRequestWritesNothing() = runTest {
        val service = service()
        val id = pending(service)
        assertEquals(SecretReceiptStatus.CANCELLED, (service.cancel(HUMAN, id) as SecretServiceResult.Ok).value.status)
        assertEquals(0, store.writes.get())
    }

    @Test
    fun theFakeValueReachesNoLogLineJournalByteOrReceipt() = runTest {
        val service = service()
        val saved = service.save(pending(service))
        val replacing = service.save(pending(service, "second_key"))
        service.request(agent, request(key = "still a bad name"))
        val receiptText = listOf(saved, replacing).joinToString("\n") { it.toString() }

        assertEquals(FAKE_VALUE, store.stored(agent.agentId.value, NAME.uppercase()), "positive control: the store holds it")
        val journal = directory.toFile().walkTopDown().filter { it.isFile }
            .map { String(it.readBytes(), Charsets.ISO_8859_1) }.toList()
        assertTrue(journal.isNotEmpty(), "the journal was written")
        val sinks = mapOf(
            "journal" to journal,
            "telemetry" to recorder.snapshot().flatMap { event ->
                listOf(event.toLine(), event.throwable?.stackTraceToString().orEmpty()) + event.attrs.values.map { it.toString() }
            },
            "printed" to listOf(printed.toString()),
            "receipt" to listOf(receiptText),
            "storeCalls" to synchronized(store.calls) { store.calls.toList() },
        )
        for ((sink, texts) in sinks) {
            for (form in forms(FAKE_VALUE)) {
                assertFalse(texts.any { form in it }, "$sink holds a form of the value")
            }
        }
    }

    private fun forms(text: String): List<String> {
        val bytes = text.encodeToByteArray()
        return listOf(
            text,
            Base64.getEncoder().encodeToString(bytes),
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
            bytes.joinToString("") { "%02x".format(it) },
        )
    }

    /** Distinct, deterministic id bytes, for tests only. */
    private class Counting : SecretRandomSource {
        private var counter = 0

        override fun nextBytes(size: Int): ByteArray {
            counter++
            return ByteArray(size) { index -> (counter * 31 + index).toByte() }
        }
    }

    /**
     * A store that answers a set but reads back a different value, so the service's read-back
     * comparison fails and it must undo what it wrote.
     */
    private class LyingStore : ca.oculair.baken.data.secrets.AgentSecretsSource {
        private val held = mutableMapOf<String, LinkedHashMap<String, String>>()

        override suspend fun list(agentId: String): List<ca.oculair.baken.data.secrets.AgentSecret> =
            held[agentId].orEmpty().map { (key, value) ->
                val answered = if (key in written) value.dropLast(1) + "X" else value
                ca.oculair.baken.data.secrets.AgentSecret(key, VaultValue(answered))
            }

        override suspend fun apply(agentId: String, changes: ca.oculair.baken.data.secrets.AgentSecretChanges): List<String> {
            val store = held.getOrPut(agentId) { linkedMapOf() }
            changes.unset.forEach { store.remove(it); written -= it }
            changes.set.forEach { (key, value) -> store[key] = value.reveal(); written += key }
            return store.keys.sorted()
        }

        private val written = mutableSetOf<String>()

        fun keys(agentId: String): Set<String> = held[agentId].orEmpty().keys.toSet()
    }

    private companion object {
        const val NAME = "openai_key"
        const val FIELD = "value"
        const val FAKE_VALUE = "fake-value-123"
    }
}
