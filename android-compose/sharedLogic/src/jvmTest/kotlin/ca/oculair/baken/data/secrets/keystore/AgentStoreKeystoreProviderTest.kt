package ca.oculair.baken.data.secrets.keystore

import ca.oculair.baken.data.secrets.AgentSecretsException
import ca.oculair.baken.plugin.keystore.HealthStatus
import ca.oculair.baken.plugin.keystore.KeystoreErrorCode
import ca.oculair.baken.plugin.keystore.KeystoreProviderId
import ca.oculair.baken.plugin.keystore.KeystoreResult
import ca.oculair.baken.plugin.keystore.PutOptions
import ca.oculair.baken.plugin.keystore.SecretField
import ca.oculair.baken.plugin.keystore.SecretPath
import ca.oculair.baken.plugin.keystore.SecretRef
import ca.oculair.baken.plugin.keystore.SecretScope
import ca.oculair.baken.plugin.keystore.SecretValue
import ca.oculair.baken.plugin.keystore.WriteMode
import ca.oculair.baken.plugin.keystore.errorOrNull
import ca.oculair.baken.plugin.keystore.valueOrNull
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The keystore provider over the App Server's per-agent secret store: one slot is one agent plus
 * one name, names are normalized once and never repaired, and a write is create-or-replace
 * according to a list taken immediately before it.
 */
class AgentStoreKeystoreProviderTest {
    private val store = FakeAgentSecretsStore()
    private val provider = AgentStoreKeystoreProvider(store)

    /** The value every test writes; obviously not a secret, and scanned for in every sink. */
    private val fakeValue = FAKE_VALUE

    private fun ref(agent: String = AGENT, name: String = "openai_key", field: String = FIELD) =
        SecretRef(Provider, SecretPath("agents/$agent/$name"), SecretField(field))

    private suspend fun putMode(mode: WriteMode, target: SecretRef, text: String = fakeValue) =
        provider.put(target, bytes(text), PutOptions(mode))

    private fun bytes(text: String) = SecretValue.ofBytes(text.encodeToByteArray())

    private fun SecretValue.text(): String = revealSecretBytes { it.decodeToString() }

    @Test
    fun aMissingSlotIsCreatedFromAnEmptyListing() = runTest {
        assertEquals(KeystoreResult.Done, putMode(WriteMode.CREATE, ref()))
        assertEquals(fakeValue, store.stored(AGENT, "OPENAI_KEY"), "the store holds the normalized name")

        val written = store.calls.filter { it.startsWith("secret_apply") }
        assertEquals(listOf("secret_apply $AGENT OPENAI_KEY"), written, "one batch, one key")
    }

    @Test
    fun aReplaceOnlyWriteOnAMissingSlotIsRefusedAndWritesNothing() = runTest {
        val refused = putMode(WriteMode.REPLACE, ref())

        assertEquals(KeystoreErrorCode.NOT_FOUND, refused.errorOrNull()?.code)
        assertEquals(0, store.writes.get(), "the store was never asked to write")
        assertTrue(store.keys(AGENT).isEmpty())
    }

    @Test
    fun aReplaceOnlyWriteOnAHeldSlotReplacesIt() = runTest {
        store.seed(AGENT, "OPENAI_KEY", "old-value")
        assertEquals(KeystoreResult.Done, putMode(WriteMode.REPLACE, ref()))
        assertEquals(fakeValue, store.stored(AGENT, "OPENAI_KEY"))
    }

    @Test
    fun aCreateOnlyWriteOnAHeldSlotIsRefusedAndKeepsTheOldValue() = runTest {
        store.seed(AGENT, "OPENAI_KEY", "old-value")
        val refused = putMode(WriteMode.CREATE, ref())

        assertEquals(KeystoreErrorCode.CONFLICT, refused.errorOrNull()?.code)
        assertEquals("old-value", store.stored(AGENT, "OPENAI_KEY"), "nothing was replaced")
    }

    @Test
    fun anotherAgentsSlotOfTheSameNameIsNeitherCreatedNorReplaced() = runTest {
        store.seed(OTHER_AGENT, "OPENAI_KEY", "other-agent-value")

        assertEquals(KeystoreResult.Done, putMode(WriteMode.CREATE, ref(agent = AGENT)))
        assertEquals("other-agent-value", store.stored(OTHER_AGENT, "OPENAI_KEY"), "the other agent's slot is untouched")
        assertEquals(fakeValue, store.stored(AGENT, "OPENAI_KEY"))
    }

    @Test
    fun aNameIsNormalizedBeforeItIsWrittenAndReadBack() = runTest {
        assertEquals(KeystoreResult.Done, putMode(WriteMode.CREATE, ref(name = "OpenAi_Key")))
        assertEquals(fakeValue, store.stored(AGENT, "OPENAI_KEY"))
        assertEquals(fakeValue, provider.get(ref()).valueOrNull()?.text())
    }

    @Test
    fun aNameThatStaysInvalidIsRefusedAndNothingIsWritten() = runTest {
        val refused = putMode(WriteMode.CREATE, ref(name = "not a name"))
        assertEquals(KeystoreErrorCode.INVALID_REF, refused.errorOrNull()?.code)
        assertNull(provider.get(ref(name = "not a name")).valueOrNull())
        assertEquals(0, store.writes.get(), "no name is repaired into a write")
        assertTrue(store.calls.none { it.startsWith("secret_apply") })
    }

    @Test
    fun aNameThatBecomesValidOnlyAfterNormalizationIsAccepted() = runTest {
        assertEquals(KeystoreResult.Done, putMode(WriteMode.CREATE, ref(name = "lower_key")))
        assertEquals(setOf("LOWER_KEY"), store.keys(AGENT))
    }

    @Test
    fun getKeepsTheOneKeyAndAnswersNotFoundForAMissingSlot() = runTest {
        store.seed(AGENT, "OPENAI_KEY", fakeValue)
        store.seed(AGENT, "OTHER_KEY", "other-value")
        store.seed(OTHER_AGENT, "OPENAI_KEY", "other-agent-value")

        assertEquals(fakeValue, provider.get(ref()).valueOrNull()?.text())
        assertEquals(KeystoreErrorCode.NOT_FOUND, provider.get(ref(name = "absent")).errorOrNull()?.code)
        assertTrue(store.calls.none { it.contains("OTHER_AGENT") }, "another agent's store is never read")
    }

    @Test
    fun listAnswersNamesOnlyInScope() = runTest {
        store.seed(AGENT, "OPENAI_KEY", fakeValue)
        store.seed(AGENT, "GITHUB_TOKEN", "another-value")

        val listed = provider.list(SecretScope(Provider, SecretPath("agents/$AGENT"))).valueOrNull()
        assertEquals(listOf("agents/$AGENT/GITHUB_TOKEN", "agents/$AGENT/OPENAI_KEY"), listed?.entries?.map { it.path.value })
        assertTrue(listed?.entries?.none { fakeValue in it.toString() } == true, "a listing never carries a value")
    }

    @Test
    fun listWithoutAnAgentPrefixIsRefused() = runTest {
        assertEquals(KeystoreErrorCode.INVALID_REF, provider.list(SecretScope(Provider)).errorOrNull()?.code)
    }

    @Test
    fun deleteUnsetsTheOneKeyAndAnswersNotFoundWhenAbsent() = runTest {
        store.seed(AGENT, "OPENAI_KEY", fakeValue)

        assertEquals(KeystoreResult.Done, provider.delete(ref().item))
        assertTrue(store.keys(AGENT).isEmpty(), "the key is gone")
        assertEquals(KeystoreErrorCode.NOT_FOUND, provider.delete(ref().item).errorOrNull()?.code)
        assertTrue(store.calls.contains("secret_apply $AGENT OPENAI_KEY"), "an unset, not a set")
    }

    @Test
    fun aDeleteWithAFieldIsRefused() = runTest {
        assertEquals(KeystoreErrorCode.INVALID_REF, provider.delete(ref()).errorOrNull()?.code)
    }

    @Test
    fun anUnreachableStoreIsUnavailableAndNotAnException() = runTest {
        store.failWith = AgentSecretsException("the App Server refused secret_list.")
        assertEquals(KeystoreErrorCode.UNAVAILABLE, putMode(WriteMode.CREATE, ref()).errorOrNull()?.code)
        assertEquals(KeystoreErrorCode.UNAVAILABLE, provider.get(ref()).errorOrNull()?.code)
        assertEquals(HealthStatus.UNAVAILABLE, provider.health().status)
    }

    @Test
    fun theCallerStillOwnsTheValueAfterAWrite() = runTest {
        val held = bytes(fakeValue)
        provider.put(ref(), held, PutOptions(WriteMode.CREATE))
        assertEquals(fakeValue, held.text(), "the writer compares it with what the store read back")
    }

    @Test
    fun listUnderOneItemAnswersOnlyThatItemWithoutAField() = runTest {
        store.seed(AGENT, "OPENAI_KEY", fakeValue)
        store.seed(AGENT, "GITHUB_TOKEN", "another-value")
        val listed = provider.list(SecretScope(Provider, ref(name = "OPENAI_KEY").path)).valueOrNull()
        assertEquals(listOf(ref(name = "OPENAI_KEY").item), listed?.entries)
        assertEquals(emptyList(), provider.list(SecretScope(Provider, ref(name = "ABSENT").path)).valueOrNull()?.entries)
    }

    private companion object {
        const val AGENT = "agent-baken-test"
        const val OTHER_AGENT = "agent-other-test"
        const val FIELD = "value"
        const val FAKE_VALUE = "fake-value-123"
        val Provider = KeystoreProviderId("appserver.agentstore")
    }
}
