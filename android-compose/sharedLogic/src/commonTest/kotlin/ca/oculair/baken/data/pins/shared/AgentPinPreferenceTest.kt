package ca.oculair.baken.data.pins.shared

import ca.oculair.baken.data.clientstore.AgentPinPreference

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.runtime.BackendId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentPinPreferenceTest {
    private val server = MutableStateFlow(AgentPinsState(true, AgentPinsSnapshot(1, listOf(AgentId("a"))), true))
    private val backend = BackendId("home")
    private val device = InMemorySecureSettingsStore()

    @Test
    fun emptyOverrideSurvivesRestartAndResetUsesLatestHostWithoutChangingOtherDevice() {
        val phone = AgentPinPreference(backend, device, server)
        val desktop = AgentPinPreference(backend, InMemorySecureSettingsStore(), server)
        assertEquals(listOf(AgentId("a")), phone.ids.value)
        phone.useLocal(emptyList())
        val reopened = AgentPinPreference(backend, device, server)
        server.value = server.value.copy(live = false)
        assertTrue(reopened.overridden.value)
        assertTrue(reopened.ids.value.isEmpty())
        assertEquals(listOf(AgentId("a")), desktop.ids.value)
        server.value = AgentPinsState(true, AgentPinsSnapshot(2, listOf(AgentId("b"))), true)
        assertEquals(listOf(AgentId("b")), desktop.ids.value)
        assertTrue(reopened.ids.value.isEmpty())
        reopened.followHost()
        assertFalse(reopened.overridden.value)
        assertEquals(desktop.ids.value, reopened.ids.value)
        assertFalse(AgentPinPreference(backend, device, server).overridden.value)
    }

    @Test
    fun localChoiceIsScopedAndDoesNotOverwriteLegacyFavourites() {
        device.putString("favorite_agent_id", "legacy")
        val phone = AgentPinPreference(backend, device, server)
        phone.useLocal(listOf(AgentId("local")))
        val other = AgentPinPreference(BackendId("work"), device, server)
        assertFalse(other.overridden.value)
        assertEquals(listOf(AgentId("a")), other.ids.value)
        assertEquals("legacy", device.getString("favorite_agent_id"))
        assertEquals(listOf(AgentId("local")), phone.ids.value)
    }
}
