package com.letta.mobile.data.settings

import com.letta.mobile.data.repository.api.FeatureFlag
import com.letta.mobile.data.repository.api.ISettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * This device's switch for [flag], persisted in [settings]. It shows [FeatureFlag.defaultEnabled]
 * until the stored value arrives; a write applies at once and is saved on [scope].
 */
internal fun featureFlagSetting(settings: ISettingsRepository, scope: CoroutineScope, flag: FeatureFlag): SettingValue<Boolean> {
    val value = MutableStateFlow(flag.defaultEnabled)
    scope.launch { settings.getFeatureFlag(flag).collect { value.value = it } }
    return SettingValue(value.asStateFlow()) { on ->
        value.value = on
        scope.launch { settings.setFeatureFlag(flag, on) }
    }
}
