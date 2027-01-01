package ca.oculair.baken.ui.window.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

class DesktopQuitTest {
    @Test
    fun aCleanWorkspaceConsentsInsideTheCallback() = runTest {
        var exits = 0
        val system = DesktopSystemQuit { exits++ }
        system.request()
        assertEquals(1, exits)
        system.workspace = DesktopQuit(this, { true }, { exits++ }, { error(it) })
        system.request()
        assertEquals(2, exits)
    }

    @Test
    fun repeatedSystemRequestsNeverConfirmOrArmDiscard() = runTest {
        var exits = 0
        val notices = mutableListOf<String>()
        val gate = DesktopQuit(this, { false }, { exits++ }, { notices += it })
        repeat(2) { gate.request(system = true) }
        assertTrue(notices.none { "discard" in it })
        gate.request(system = false)
        yield()
        assertTrue("discard" in notices.last())
        gate.request(system = true)
        assertEquals(0, exits)
        gate.request(system = false)
        yield()
        assertEquals(1, exits)
    }

    @Test
    fun failedWriteKeepsTheWorkspaceOpenUntilARealRetrySucceeds() = runTest {
        var blocked = true
        var exits = 0
        val notices = mutableListOf<String>()
        val gate = DesktopQuit(this, { if (blocked) error("Blocked write") else true }, { exits++ }, { notices += it })
        gate.request(system = true)
        assertEquals(0, exits)
        assertEquals(1, notices.size)
        blocked = false
        gate.request(system = true)
        assertEquals(1, exits)
    }

    @Test
    fun suspendedSaveCoalescesRequestsAndNeverExitsAfterTheVeto() = runTest {
        val saved = CompletableDeferred<Boolean>()
        var attempts = 0
        var exits = 0
        val notices = mutableListOf<String>()
        val gate = DesktopQuit(this, {
            attempts++
            saved.await()
        }, { exits++ }, { notices += it })
        gate.request(system = true)
        gate.request(system = true)
        gate.request(system = false)
        yield()
        assertEquals(1, attempts)
        saved.complete(true)
        yield()
        assertEquals(0, exits)
        assertEquals(1, notices.size)
        gate.request(system = true)
        assertEquals(1, exits)
    }
}
