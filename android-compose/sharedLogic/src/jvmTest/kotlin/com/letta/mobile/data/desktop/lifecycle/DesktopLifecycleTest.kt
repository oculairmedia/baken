package com.letta.mobile.data.desktop.lifecycle

import com.letta.mobile.data.clientstore.LoginWindowPreference
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopLifecycleTest {
    @Test
    fun loginOnlyHidesTheWindowWhenThePreferenceIsEnabled() {
        val store = InMemorySecureSettingsStore()
        val first = LoginWindowPreference(store)
        assertTrue(first.initiallyVisible(host(login = true)))
        first.startHidden = true
        val nextLaunch = LoginWindowPreference(store)
        assertFalse(nextLaunch.initiallyVisible(host(login = true)))
        assertTrue(nextLaunch.initiallyVisible(host(login = false)))
    }

    @Test
    fun requestsBeforeAttachmentAreReplayedOnceAndLaterActivationsStillRaiseTheWindow() {
        val restore = DesktopWindowRestore()
        var raises = 0
        assertFalse(restore.restoreRequested.value)
        restore.show()
        restore.show()
        assertTrue(restore.restoreRequested.value)
        restore.attach { raises++ }
        assertEquals(1, raises)
        restore.show()
        assertEquals(2, raises)
    }

    @Test
    fun normalAttachmentDoesNotRequestFocus() {
        DesktopWindowRestore().attach { error("Ordinary launch must respect the window manager") }
    }

    @Test
    fun pairsStallsWithMonotonicDurations() {
        var nanos = 1_000_000L
        val recorded = mutableListOf<Long?>()
        val watchdog = DesktopStallMonitor({ nanos }, recorded::add)
        watchdog.onResponsive()
        watchdog.onUnresponsive()
        nanos += 5_000_000L
        watchdog.onUnresponsive()
        watchdog.onResponsive()
        watchdog.onResponsive()
        assertEquals(listOf(null, 5L), recorded)
    }

    private fun host(login: Boolean) = object : DesktopLifecycle {
        override fun hostMetrics() = DesktopSystemSnapshot()
        override fun wasStartedAtLogin() = login
        override fun connectivity() = emptyFlow<Boolean?>()
    }
}
