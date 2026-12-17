package com.letta.mobile.web.data

import androidx.compose.runtime.mutableStateOf
import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.data.pairing.PairedHost
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.data.storage.SecureSettingsStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** A paired host becomes the web backend at once and after a reload, with no token. */
class WebPairedHostStoreTest {
    private val nodeId = "ab".repeat(32)

    @Test
    fun anUncommittedOrSupersededAdmissionDoesNotReplaceTheBackend() {
        val storage = WebSettingsStore(InMemorySecureSettingsStore())
        val config = mutableStateOf(storage.load())
        val hosts = WebPairedHostStore(config, storage)
        val before = config.value
        val commit = hosts.stage(PairedHost(nodeId, nodeId))
        assertEquals(before, config.value)
        assertEquals(before, storage.load())
        val replacement = before.copy(serverUrl = "wss://replacement.test/ws")
        config.value = replacement
        storage.saveBackend(replacement)
        assertFailsWith<IllegalStateException> { commit() }
        assertEquals(replacement, config.value)
        assertEquals(replacement, storage.load())
    }

    @Test
    fun aRejectedDurableWriteLeavesBothTheCurrentAndReloadedBackendUntouched() = runTest {
        val disk = InMemorySecureSettingsStore()
        val settings = WebSettingsStore(disk)
        val previous = settings.load().copy(mode = LettaConfig.Mode.LOCAL, serverUrl = "wss://previous.test/ws")
        settings.saveBackend(previous)
        val config = mutableStateOf(previous)
        val blocked = object : SecureSettingsStore by disk {
            override fun putDurableString(key: String, value: String) {
                error("storage blocked")
            }
        }
        val failing = WebPairedHostStore(config, WebSettingsStore(blocked))
        val paired = PairedHost(nodeId, nodeId)
        assertFailsWith<IllegalStateException> { failing.saveAndActivate(paired) }
        assertEquals(previous, config.value)
        assertEquals(previous, settings.load())

        WebPairedHostStore(config, settings).saveAndActivate(paired)
        val saved = config.value
        assertEquals(LettaConfig.Mode.SELF_HOSTED, saved.mode)
        assertEquals(paired.serverUrl, saved.serverUrl)
        assertEquals(saved, settings.load())
        val other = "cd".repeat(32)
        assertFailsWith<IllegalStateException> { failing.saveAndActivate(PairedHost(other, other)) }
        assertEquals(saved, config.value)
        assertEquals(saved, settings.load())
        settings.saveBackend(previous)
        assertEquals(previous, settings.load())
    }

    @Test
    fun aPairedHostIsTheBackendNowAndAfterAReloadWithoutAToken() = runTest {
        val settings = InMemorySecureSettingsStore()
        val config = mutableStateOf(
            LettaConfig(id = "default", mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = "wss://old.test/ws", accessToken = "old-token"),
        )

        WebPairedHostStore(config, WebSettingsStore(settings)).saveAndActivate(PairedHost(nodeId, nodeId))

        assertEquals("iroh://$nodeId", config.value.serverUrl)
        assertEquals(LettaConfig.Mode.SELF_HOSTED, config.value.mode)
        assertNull(config.value.accessToken, "the one-time invite is never kept as a credential")
        val reloaded = WebSettingsStore(settings).load()
        assertEquals("iroh://$nodeId", reloaded.serverUrl)
        assertEquals(LettaConfig.Mode.SELF_HOSTED, reloaded.mode)
        assertNull(reloaded.accessToken)
    }
}
