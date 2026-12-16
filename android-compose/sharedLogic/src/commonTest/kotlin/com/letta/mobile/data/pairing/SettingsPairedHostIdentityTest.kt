package com.letta.mobile.data.pairing

import com.letta.mobile.data.model.LettaConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class SettingsPairedHostIdentityTest {
    private val endpoint = "ab".repeat(32)
    private val neighbour = endpoint.dropLast(2) + "cd"
    private val paired = PairedHost(endpoint, "$endpoint@new:443")
    private val shortId = "paired-abababababab"

    @Test
    fun onlyTheFullRemoteIrohEndpointCanSelectAnExistingConfig() = runTest {
        val unrelated = listOf(
            remote("website", "https://example.invalid/$endpoint"),
            remote("hint", "iroh://$neighbour@$endpoint:443"),
            remote("broken", "iroh://$endpoint@no-port"),
            LettaConfig("local", LettaConfig.Mode.LOCAL, "iroh://$endpoint"),
        )
        val sink = Configs(unrelated)
        SettingsPairedHostStore(sink).saveAndActivate(paired)

        assertEquals(unrelated + remote(shortId, paired.serverUrl), sink.currentConfigs())
        assertEquals(listOf(shortId), sink.activations)
    }

    @Test
    fun equivalentAddressesPreserveTheSavedIdAndRefreshTheDialHint() = runTest {
        // Iroh endpoint ticket with a variant byte, 32 bytes of 0xab and no address hints.
        val ticket = "endpointacv2xk5lvov2xk5lvov2xk5lvov2xk5lvov2xk5lvov2xk5lvov2waa"
        val uppercase = endpoint.uppercase()
        for (url in listOf("https://iroh://$uppercase@old:1", "iroh://$ticket")) {
            val previous = remote("custom-id", url).copy(accessToken = "old")
            val sink = Configs(listOf(previous))
            SettingsPairedHostStore(sink).saveAndActivate(paired.copy(nodeId = uppercase))

            val saved = sink.currentConfigs().single()
            assertEquals(previous.id, saved.id)
            assertEquals(paired.serverUrl, saved.serverUrl)
            assertNull(saved.accessToken)
            assertEquals(listOf(previous.id), sink.activations)
        }
    }

    @Test
    fun aPrefixCollisionAllocatesAFreeIdAndReusesItOnRepairing() = runTest {
        val existing = listOf(remote(shortId, "iroh://$neighbour"), remote("$shortId-2", "wss://example.invalid"))
        val sink = Configs(existing)
        val store = SettingsPairedHostStore(sink)
        store.saveAndActivate(paired)
        val allocated = sink.activations.single()
        assertTrue(existing.none { it.id == allocated })

        val refreshed = PairedHost(endpoint, endpoint)
        store.saveAndActivate(refreshed)
        assertEquals(existing + remote(allocated, refreshed.serverUrl), sink.currentConfigs())
        assertEquals(listOf(allocated, allocated), sink.activations)
    }

    @Test
    fun anAmbiguousSavedIdNeverOverwritesAnotherHost() = runTest {
        val existing = listOf(remote("same", "iroh://$neighbour"), remote("same", paired.serverUrl))
        val sink = Configs(existing)
        SettingsPairedHostStore(sink).saveAndActivate(paired)

        assertEquals(existing + remote(shortId, paired.serverUrl), sink.currentConfigs())
        assertEquals(listOf(shortId), sink.activations)
    }

    @Test
    fun mismatchedAndInvalidAddressesNeverReachPersistence() = runTest {
        val sink = Configs()
        val store = SettingsPairedHostStore(sink)
        for (address in listOf(neighbour, "broken")) {
            assertFailsWith<IllegalArgumentException> { store.saveAndActivate(PairedHost(endpoint, address)) }
        }
        assertTrue(sink.currentConfigs().isEmpty())
        assertTrue(sink.activations.isEmpty())
    }

    @Test
    fun overlappingPairingsCannotReserveTheSameIdWhileTheFirstSaveIsSuspended() = runTest {
        val sink = Configs()
        val gate = CompletableDeferred<Unit>()
        sink.nextSave = gate
        val first = launch(start = CoroutineStart.UNDISPATCHED) { SettingsPairedHostStore(sink).saveAndActivate(paired) }
        val other = PairedHost(neighbour, neighbour)
        val second = launch(start = CoroutineStart.UNDISPATCHED) { SettingsPairedHostStore(sink).saveAndActivate(other) }
        assertTrue(sink.activations.isEmpty())
        gate.complete(Unit)
        first.join()
        second.join()

        val saved = sink.currentConfigs()
        assertEquals(listOf(paired.serverUrl, other.serverUrl), saved.map { it.serverUrl })
        assertNotEquals(saved.first().id, saved.last().id)
        assertEquals(saved.map { it.id }, sink.activations)
    }

    private fun remote(id: String, url: String) = LettaConfig(id, LettaConfig.Mode.SELF_HOSTED, url)

    // Match the settings repository's replace-by-id behavior, including the suspension before commit.
    private class Configs(initial: List<LettaConfig> = emptyList()) : BackendConfigSink {
        private val rows = initial.toMutableList()
        val activations = mutableListOf<String>()
        var nextSave: CompletableDeferred<Unit>? = null

        override fun currentConfigs(): List<LettaConfig> = rows.toList()

        override suspend fun save(config: LettaConfig) {
            val gate = nextSave
            nextSave = null
            gate?.await()
            val index = rows.indexOfFirst { it.id == config.id }
            if (index < 0) rows.add(config) else rows[index] = config
        }

        override suspend fun activate(configId: String) {
            check(rows.any { it.id == configId })
            activations.add(configId)
        }
    }
}
