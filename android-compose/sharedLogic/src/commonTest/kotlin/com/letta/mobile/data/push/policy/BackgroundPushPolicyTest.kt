package com.letta.mobile.data.push.policy

import com.letta.mobile.data.clientstore.BackgroundPushPreferences
import com.letta.mobile.data.clientstore.ClientStoreEntries
import com.letta.mobile.data.clientstore.ClientStoreKind
import com.letta.mobile.data.push.PushTransportStatus
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class BackgroundPushPolicyTest {
    @Test
    fun everyModeHonoursTheNotificationPermissionAndAcknowledgedRegistration() {
        val cases = listOf(
            PushTransportStatus.Resolving to false,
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
    fun storedModeSelectsBackgroundTransportBeforeTheHostIsAvailable() {
        val store = InMemorySecureSettingsStore()
        val settings = BackgroundPushPreferences(store)
        assertEquals(BackgroundPushPreference.Auto, settings.preference.value)
        val entry = ClientStoreEntries.declarationOf("android.push.delivery-mode")
        assertEquals(ClientStoreKind.ConnectionBootstrap, entry?.kind)
        for (mode in BackgroundPushPreference.entries) {
            settings.set(mode)
            val restored = BackgroundPushPreferences(store).preference.value
            assertEquals(mode, restored)
            assertEquals(
                mode != BackgroundPushPreference.Disabled,
                shouldRunForegroundPushService(restored, PushTransportStatus.Unconfigured, hasNotificationPermission = true),
            )
        }
    }
}
