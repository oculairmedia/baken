package com.letta.mobile.data.push.policy

import com.letta.mobile.data.push.PushTransportStatus

enum class BackgroundPushPreference { Auto, AlwaysConnected, Disabled }

/** Whether this phone needs the legacy persistent transport for its current registration. */
fun shouldRunForegroundPushService(
    preference: BackgroundPushPreference,
    status: PushTransportStatus,
    hasNotificationPermission: Boolean,
): Boolean = hasNotificationPermission && when (preference) {
    BackgroundPushPreference.Disabled -> false
    BackgroundPushPreference.AlwaysConnected -> true
    BackgroundPushPreference.Auto -> status !is PushTransportStatus.Active && status != PushTransportStatus.Resolving
}
