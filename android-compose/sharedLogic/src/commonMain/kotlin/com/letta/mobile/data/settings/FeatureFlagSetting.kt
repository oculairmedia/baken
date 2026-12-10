package com.letta.mobile.data.settings

import com.letta.mobile.data.repository.api.FeatureFlag
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.io.IOException

/**
 * This device's switch for [flag], kept in [settings]: it shows the flag's default until the stored
 * value arrives; a write applies at once and is saved on [scope]. A save that does not reach storage
 * puts the switch back to the stored value, so it never shows a choice that was not kept.
 */
internal fun featureFlagSetting(settings: ISettingsRepository, flag: FeatureFlag, scope: CoroutineScope): SettingValue<Boolean> {
    val stored = MutableStateFlow(flag.defaultEnabled)
    val shown = MutableStateFlow(flag.defaultEnabled)
    scope.launch {
        settings.getFeatureFlag(flag).collect { value ->
            stored.value = value
            shown.value = value
        }
    }
    return SettingValue(shown.asStateFlow()) { on ->
        shown.value = on
        scope.launch {
            try {
                settings.setFeatureFlag(flag, on)
            } catch (failure: IOException) {
                shown.value = stored.value
                Telemetry.error(TAG, "save.failed", failure, "flag" attr flag.name)
            }
        }
    }
}

private const val TAG = "FeatureFlagSetting"
