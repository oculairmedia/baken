@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.settings

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.push.PushDistributorInfo
import com.letta.mobile.data.push.PushTransport
import com.letta.mobile.data.push.PushTransportStatus
import com.letta.mobile.data.push.policy.BackgroundDeliverySettings
import com.letta.mobile.data.push.policy.BackgroundPushPreference
import com.letta.mobile.ui.settings.push.pushSettingsContributions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

class PushDeliverySettingsUiTest {
    @Test
    fun deliveryStatusAndResyncFollowTheCurrentPhonePolicy() = runComposeUiTest {
        val settings = RecordingDelivery()
        setContent {
            Frame {
                val contribution = pushSettingsContributions(settings) { error("No battery exemption is available") }.single()
                SettingsContributionSection(contribution)
            }
        }

        onNodeWithText("Google Web Push · encrypted").assertIsDisplayed()
        val resync = onNodeWithTag(SettingsSectionTags.ACTION_PREFIX + "push-sync")
        resync.assertIsEnabled().performClick()
        runOnIdle { assertEquals(1, settings.syncRequests) }

        runOnIdle { settings.status.value = PushTransportStatus.HostUnsupported("Unsupported host") }
        onNodeWithText("Fallback background service").assertIsDisplayed()
        resync.assertIsEnabled()

        runOnIdle { settings.notificationPermission.value = false }
        onNodeWithText("Notifications paused").assertIsDisplayed()
        resync.assertIsNotEnabled()

        runOnIdle { settings.notificationPermission.value = true }
        resync.assertIsEnabled()
        onNodeWithTag(SettingsSectionTags.ROW_PREFIX + "push-mode").performClick()
        onNodeWithTag(SettingsSectionTags.OPTION_PREFIX + "push-mode-" + BackgroundPushPreference.Disabled.name).performClick()
        onNodeWithText("Notifications paused").assertIsDisplayed()
        resync.assertIsNotEnabled()
        runOnIdle {
            assertEquals(BackgroundPushPreference.Disabled, settings.preference.value)
            assertEquals(1, settings.syncRequests)
        }
    }

    private class RecordingDelivery : BackgroundDeliverySettings, PushTransport {
        override val transport: PushTransport get() = this
        override val preference = MutableStateFlow(BackgroundPushPreference.Auto)
        override val notificationPermission = MutableStateFlow(true)
        override val status = MutableStateFlow<PushTransportStatus>(PushTransportStatus.Active("Embedded", isEmbeddedFcm = true))
        override val canRequestBatteryExemption = false
        var syncRequests = 0
            private set

        override fun select(mode: BackgroundPushPreference) { preference.value = mode }
        override fun syncNow() { syncRequests++ }
        override fun selectedDistributorId(): String? = null
        override fun availableDistributors() = emptyList<PushDistributorInfo>()
        override suspend fun distributors() = availableDistributors()
        override suspend fun selectDistributor(id: String) = error("No distributor choices in this fixture")
        override suspend fun setEnabled(enabled: Boolean) = error("The settings contribution does not own transport policy")
    }
}
