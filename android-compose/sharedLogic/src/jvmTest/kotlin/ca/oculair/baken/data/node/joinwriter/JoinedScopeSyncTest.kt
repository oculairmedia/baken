package ca.oculair.baken.data.node.joinwriter

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class JoinedScopeSyncTest {
    @Test
    fun retainsKnownScopeWhileObservedWorkerIsBusy() {
        val scope = ScopeSync()
        scope.updatePresence(onDisk = true, running = false, observedBusy = false)
        scope.updatePresence(onDisk = false, running = false, observedBusy = true)
        assertTrue(scope.present, "Missing record must not erase observed activity")
        scope.updatePresence(onDisk = false, running = false, observedBusy = false)
        assertFalse(scope.present)
    }
}
