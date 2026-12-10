package com.letta.mobile.data.node.core

import com.letta.mobile.data.repository.api.FeatureFlag
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.settings.SettingValue
import com.letta.mobile.data.settings.persistedSetting
import com.letta.mobile.util.Telemetry
import kotlinx.coroutines.CoroutineScope

/**
 * This device's core node switch, persisted in [settings] under [FeatureFlag.CORE_LIGHT_NODE] (a
 * device-local preference: whether this device runs a node is not shared state). Off until the
 * stored value arrives; a write applies at once and is saved on [scope]. A save that fails puts the
 * switch back to the stored value and is reported.
 */
fun coreNodeOptInSetting(settings: ISettingsRepository, scope: CoroutineScope): SettingValue<Boolean> {
    val flag = FeatureFlag.CORE_LIGHT_NODE
    return scope.persistedSetting(
        initial = flag.defaultEnabled,
        stored = settings.getFeatureFlag(flag),
        onSaveFailed = { Telemetry.error("BakenCoreNode", "optIn.saveFailed", it) },
    ) { settings.setFeatureFlag(flag, it) }
}
