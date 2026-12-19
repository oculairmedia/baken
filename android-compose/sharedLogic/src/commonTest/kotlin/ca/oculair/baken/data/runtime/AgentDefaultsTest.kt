package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** letta-mobile-k5nbq.9: per-agent defaults survive a restart and refuse a relative cwd. */
class AgentDefaultsTest {
    private val agent = AgentId("agent-1")

    @Test
    fun anAbsoluteCwdIsNormalizedAndReloaded() {
        val store = InMemorySecureSettingsStore()
        StoredAgentDefaults(store).setCwd(agent, "/work/repo/")
        assertEquals("/work/repo", StoredAgentDefaults(store).cwd(agent))
    }

    @Test
    fun aRelativeCwdIsRefusedAndABlankPathClearsTheDefault() {
        val defaults = StoredAgentDefaults(InMemorySecureSettingsStore())
        defaults.setCwd(agent, "relative/path")
        assertNull(defaults.cwd(agent))

        defaults.setCwd(agent, "/work/repo")
        defaults.setCwd(agent, "  ")
        assertNull(defaults.cwd(agent))
        assertTrue(defaults.entries.value.isEmpty())
    }

    @Test
    fun aClearedDefaultStaysClearedAfterARestart() {
        val store = InMemorySecureSettingsStore()
        val defaults = StoredAgentDefaults(store)
        defaults.setCwd(agent, "/work")
        defaults.setCwd(agent, null)
        assertNull(StoredAgentDefaults(store).cwd(agent))
    }

    @Test
    fun remoteDefaultsUseTheFullEndpointAcrossConfigRenamesAndRestarts() {
        val store = InMemorySecureSettingsStore()
        val defaults = StoredAgentDefaults(store)
        defaults.setCwd(agent, "/local")
        val legacy = store.getString(StoredAgentDefaults.KEY)
        val peer = "ab".repeat(32)
        val first = LettaConfig("paired", LettaConfig.Mode.SELF_HOSTED, "iroh://$peer@one:1234")
        val second = first.copy(serverUrl = "iroh://${peer.dropLast(2)}cd@one:1234")
        val alias = first.copy(id = "renamed", serverUrl = "iroh://${peer.uppercase()}@two:5678")
        val linux = checkNotNull(defaults.forBackend(first))
        val samePeer = checkNotNull(defaults.forBackend(alias))
        val windows = checkNotNull(defaults.forBackend(second))
        assertNull(linux.cwd(agent))
        linux.setCwd(agent, "/linux")
        assertEquals("/linux", samePeer.entries.value[agent.value]?.cwd)
        assertNull(windows.cwd(agent))
        windows.setCwd(agent, "C:/Windows")
        assertEquals("/linux", linux.cwd(agent))

        val reopened = StoredAgentDefaults(store)
        val local = first.copy(mode = LettaConfig.Mode.LOCAL)
        assertEquals("/local", reopened.forBackend(local)?.cwd(agent))
        assertEquals("/linux", reopened.forBackend(alias)?.cwd(agent))
        assertEquals("C:/Windows", reopened.forBackend(second)?.cwd(agent))
        checkNotNull(reopened.forBackend(first)).setCwd(agent, null)
        assertNull(reopened.forBackend(alias)?.cwd(agent))
        assertEquals(legacy, store.getString(StoredAgentDefaults.KEY))
    }

    @Test
    fun directServersAndOverridesCannotBorrowLocalOrPairedDefaults() {
        val defaults = StoredAgentDefaults(InMemorySecureSettingsStore())
        val direct = LettaConfig("server", LettaConfig.Mode.SELF_HOSTED, "wss://one.example/ws")
        val other = direct.copy(serverUrl = "wss://two.example/ws")
        val local = direct.copy(mode = LettaConfig.Mode.LOCAL)
        val paired = direct.copy(serverUrl = "iroh://" + "ab".repeat(32))
        defaults.setCwd(agent, "/local")
        checkNotNull(defaults.forBackend(direct)).setCwd(agent, "/remote")
        assertNull(defaults.forBackend(other)?.cwd(agent))
        assertNull(defaults.forBackend(paired, direct.serverUrl)?.cwd(agent))
        assertEquals("/remote", defaults.forBackend(local, direct.serverUrl)?.cwd(agent))
        assertEquals("/local", defaults.forBackend(local)?.cwd(agent))
        assertNull(defaults.forBackend(null))
        assertNull(defaults.forBackend(direct.copy(serverUrl = "iroh://invalid")))
        assertNull(defaults.forBackend(direct.copy(serverUrl = "ws://")))
    }

    @Test
    fun aBlankAgentIdIsIgnored() {
        val defaults = StoredAgentDefaults(InMemorySecureSettingsStore())
        defaults.setCwd(AgentId("  "), "/work")
        assertTrue(defaults.entries.value.isEmpty())
    }
}
