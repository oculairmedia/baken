package com.letta.mobile.data.node.core

import com.letta.mobile.data.repository.api.FeatureFlag
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.settings.SettingValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * This device's core node switch, persisted in [settings] under [FeatureFlag.CORE_LIGHT_NODE] (a
 * device-local preference: whether this device runs a node is not shared state). Off until the
 * stored value arrives; a write applies at once and is saved on [scope].
 */
fun coreNodeOptInSetting(settings: ISettingsRepository, scope: CoroutineScope): SettingValue<Boolean> {
    val flag = FeatureFlag.CORE_LIGHT_NODE
    val value = MutableStateFlow(flag.defaultEnabled)
    scope.launch { settings.getFeatureFlag(flag).collect { value.value = it } }
    return SettingValue(value.asStateFlow()) { on ->
        value.value = on
        scope.launch { settings.setFeatureFlag(flag, on) }
    }
}
