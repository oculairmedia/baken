package com.letta.mobile.data.push.policy

import com.letta.mobile.data.clientstore.BackgroundPushPreferences
import com.letta.mobile.data.push.PushTransportStatus
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class BackgroundPushPolicyTest {
    @Test
    fun everyModeHonoursTheNotificationPermissionAndAcknowledgedRegistration() {
        val cases = listOf(
            PushTransportStatus.Unconfigured to true,
            PushTransportStatus.Registering to true,
            PushTransportStatus.Active("ntfy", false) to false,
            PushTransportStatus.HostUnsupported("older host") to true,
            PushTransportStatus.Unavailable("no distributor") to true,
        )
        for ((status, needsFallback) in cases) {
            for (mode in BackgroundPushPreference.entries) {
                assertFalse(shouldRunForegroundPushService(mode, status, false))
                val expected = when (mode) {
                    BackgroundPushPreference.Auto -> needsFallback
                    BackgroundPushPreference.AlwaysConnected -> true
                    BackgroundPushPreference.Disabled -> false
                }
                assertEquals(expected, shouldRunForegroundPushService(mode, status, true))
            }
        }
    }

    @Test
    fun disabledModeSurvivesProcessRestart() {
        val store = InMemorySecureSettingsStore()
        val settings = BackgroundPushPreferences(store)
        assertEquals(BackgroundPushPreference.Auto, settings.preference.value)
        settings.set(BackgroundPushPreference.Disabled)
        assertEquals(BackgroundPushPreference.Disabled, BackgroundPushPreferences(store).preference.value)
    }
}
