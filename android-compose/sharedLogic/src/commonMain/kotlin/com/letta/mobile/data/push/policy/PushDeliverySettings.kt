package com.letta.mobile.data.push.policy

import com.letta.mobile.data.push.PushTransport
import com.letta.mobile.data.push.PushDistributorInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import com.letta.mobile.data.push.PushTransportStatus
import com.letta.mobile.data.settings.SettingsAction
import com.letta.mobile.data.settings.SettingsOption
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.SettingsSectionModel
import com.letta.mobile.data.settings.SettingsStatus

interface BackgroundDeliverySettings {
    val transport: PushTransport
    val preference: StateFlow<BackgroundPushPreference>
    val notificationPermission: StateFlow<Boolean>
    val canRequestBatteryExemption: Boolean
    fun select(mode: BackgroundPushPreference)
    suspend fun distributors(): List<PushDistributorInfo>
}

/** A phone host binds registration, fallback delivery, and its process lifecycle. */
interface PhoneBackgroundDelivery : BackgroundDeliverySettings {
    fun start(scope: CoroutineScope)
    fun needsFallback(): Boolean
    fun allowsIncomingPush(): Boolean
    fun reconcile(activityResumed: Boolean = false)
}

data class PushDeliverySettingsState(
    val mode: BackgroundPushPreference,
    val status: PushTransportStatus,
    val distributors: List<PushDistributorInfo>,
    val selectedDistributorId: String?,
    val notificationsAllowed: Boolean,
)

class PushSettingsActions(
    val changeMode: (BackgroundPushPreference) -> Unit,
    val changeDistributor: (String) -> Unit,
    val sync: () -> Unit,
)

fun pushDeliverySection(state: PushDeliverySettingsState, actions: PushSettingsActions): SettingsSectionModel {
    val rows = buildList {
        val label = deliveryLabel(state.mode, state.status, state.notificationsAllowed)
        add(SettingsRow.Status("push-state", "Delivery", SettingsStatus(label)))
        add(SettingsRow.Choice(
            "push-mode", "Background delivery",
            BackgroundPushPreference.entries.map { SettingsOption(it.name, it.label()) },
            state.mode.name,
        ) { key -> BackgroundPushPreference.entries.find { it.name == key }?.let(actions.changeMode) })
        if (state.distributors.isNotEmpty() && state.mode != BackgroundPushPreference.Disabled) {
            add(SettingsRow.Choice(
                "push-distributor", "Push distributor",
                state.distributors.map { SettingsOption(it.id, it.label) }, state.selectedDistributorId.orEmpty(), alwaysList = true,
                onSelect = actions.changeDistributor,
            ))
        }
        add(SettingsRow.Actions("push-sync-actions", listOf(
            SettingsAction(
                "push-sync", "Re-sync push",
                enabled = state.notificationsAllowed && state.mode != BackgroundPushPreference.Disabled,
            ) { actions.sync() },
        )))
    }
    return SettingsSectionModel("push-delivery", "Notification delivery", rows = rows)
}

private fun BackgroundPushPreference.label(): String = when (this) {
    BackgroundPushPreference.Auto -> "Automatic"
    BackgroundPushPreference.AlwaysConnected -> "Always connected"
    BackgroundPushPreference.Disabled -> "Disabled"
}

private fun deliveryLabel(mode: BackgroundPushPreference, status: PushTransportStatus, allowed: Boolean): String = when {
    !allowed || mode == BackgroundPushPreference.Disabled -> "Notifications paused"
    mode == BackgroundPushPreference.AlwaysConnected -> "Always-connected background service"
    status is PushTransportStatus.Active -> {
        val name = if (status.isEmbeddedFcm) "Google Web Push" else status.distributorName
        "$name · encrypted"
    }
    status == PushTransportStatus.Resolving -> "Checking push registration…"
    status == PushTransportStatus.Registering -> "Registering · fallback background service"
    else -> "Fallback background service"
}
