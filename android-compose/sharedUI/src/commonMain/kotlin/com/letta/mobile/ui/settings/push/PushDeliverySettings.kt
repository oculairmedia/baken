package com.letta.mobile.ui.settings.push

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.letta.mobile.data.push.PushDistributorInfo
import com.letta.mobile.data.push.PushTransportStatus
import com.letta.mobile.data.push.policy.BackgroundDeliverySettings
import com.letta.mobile.data.push.policy.BackgroundPushPreference
import com.letta.mobile.data.push.policy.PushDeliverySettingsState
import com.letta.mobile.data.push.policy.PushSettingsActions
import com.letta.mobile.data.push.policy.pushDeliverySection
import com.letta.mobile.data.settings.SettingsContribution
import com.letta.mobile.data.settings.SettingsGroup
import com.letta.mobile.data.settings.SettingsSectionModel
import kotlinx.coroutines.launch

/** Rows for platforms that can register with a background notification distributor. */
@Composable
fun pushSettingsContributions(
    settings: BackgroundDeliverySettings,
    batterySection: () -> SettingsSectionModel,
): List<SettingsContribution> {
    val mode by settings.preference.collectAsState()
    val status by settings.transport.status.collectAsState()
    val allowed by settings.notificationPermission.collectAsState()
    val scope = rememberCoroutineScope()
    var selectionRevision by remember(settings) { mutableStateOf(0) }
    val choices by produceState(emptyList<PushDistributorInfo>(), settings, status, selectionRevision) {
        value = settings.distributors()
    }
    val actions = remember(settings, scope) {
        PushSettingsActions(settings::select, { id ->
            scope.launch {
                settings.transport.selectDistributor(id)
                selectionRevision++
            }
        }, settings.transport::syncNow)
    }
    val state = PushDeliverySettingsState(mode, status, choices, settings.transport.selectedDistributorId(), allowed)
    return buildList {
        add(SettingsContribution(SettingsGroup.Notifications, pushDeliverySection(state, actions)))
        if (settings.canRequestBatteryExemption && state.needsBatteryExemption()) {
            add(SettingsContribution(SettingsGroup.Notifications, batterySection()))
        }
    }
}

private fun PushDeliverySettingsState.needsBatteryExemption(): Boolean {
    if (!notificationsAllowed || status is PushTransportStatus.Active) return false
    return when (mode) {
        BackgroundPushPreference.Auto -> status is PushTransportStatus.Unavailable
        BackgroundPushPreference.AlwaysConnected -> true
        BackgroundPushPreference.Disabled -> false
    }
}
