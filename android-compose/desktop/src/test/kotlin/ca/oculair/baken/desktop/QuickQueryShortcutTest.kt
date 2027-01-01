package ca.oculair.baken.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class QuickQueryShortcutTest {
    @Test
    fun unavailableBackendOrCollisionLeavesTheTrayRoute() {
        assertNull(quickQueryHandle(false) { error("Registration requires initialization") })
        assertNull(quickQueryHandle(true) { -1L })
        assertTrue("tray" in quickQueryShortcutHint(false))
        assertTrue("unavailable" in quickQueryShortcutHint(false))
    }

    @Test
    fun thePortalCanRejectAnAllocatedHandle() = runTest {
        assertFalse(quickQueryAvailable(null) { error("No registration to commit") })
        assertFalse(quickQueryAvailable(1L) { false })
        assertTrue(quickQueryAvailable(0L) { true })
    }

    @Test
    fun aValidHandleIncludesZero() {
        assertEquals(0L, quickQueryHandle(true) { 0L })
        assertEquals(9L, quickQueryHandle(true) { 9L })
        assertTrue("Ctrl+Shift+Space" in quickQueryShortcutHint(true))
    }
}
