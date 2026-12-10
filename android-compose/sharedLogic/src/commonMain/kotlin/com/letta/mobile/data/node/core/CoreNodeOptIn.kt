package com.letta.mobile.data.node.core

import com.letta.mobile.data.repository.api.FeatureFlag
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.settings.SettingValue
import com.letta.mobile.data.settings.persistedSetting
import kotlinx.coroutines.CoroutineScope

/**
 * This device's core node switch, persisted in [settings] under [FeatureFlag.CORE_LIGHT_NODE] (a
 * device-local preference: whether this device runs a node is not shared state). Off until the
 * stored value arrives; a write applies at once and is saved on [scope].
 */
fun coreNodeOptInSetting(settings: ISettingsRepository, scope: CoroutineScope): SettingValue<Boolean> =
    FeatureFlag.CORE_LIGHT_NODE.let { flag ->
        persistedSetting(flag.defaultEnabled, settings.getFeatureFlag(flag), scope) { settings.setFeatureFlag(flag, it) }
    }
