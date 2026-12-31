package ca.oculair.baken.data.clientstore

import ca.oculair.baken.data.compaction.CompactionKey
import ca.oculair.baken.data.shellstate.shared.SharedShellState
import ca.oculair.baken.data.shellstate.shared.SharedShellStateTest.FakeHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CompactionDismissalsTest {
    private val key = CompactionKey("test", "default")

    @Test
    fun dismissalFollowsTheHostUntilReset() = runTest {
        val host = FakeHost()
        val shell = SharedShellState(host).also { it.refresh() }
        HostDismissals(shell).save(key, false)
        val second = HostDismissals(SharedShellState(host).also { it.refresh() })
        assertEquals(false, second.saved(key).first())
        second.save(key, null)
        assertNull(shell.refresh().entries["appearance.context.test.default"])
    }

    @Test
    fun unsupportedHostKeepsDismissalsOnlyInMemory() = runTest {
        val shell = SharedShellState(FakeHost(emptySet())).also { it.refresh() }
        val first = HostDismissals(shell)
        first.save(key, true)
        assertEquals(true, first.saved(key).first())
        assertNull(HostDismissals(shell).saved(key).first())
    }
}
