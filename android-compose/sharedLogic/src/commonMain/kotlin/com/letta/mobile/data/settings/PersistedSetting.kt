package com.letta.mobile.data.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * A switch kept in [stored]: it shows [initial] until the stored value arrives; a write applies at
 * once and is saved with [save] on [scope].
 */
internal fun persistedSetting(
    initial: Boolean,
    stored: Flow<Boolean>,
    scope: CoroutineScope,
    save: suspend (Boolean) -> Unit,
): SettingValue<Boolean> {
    val value = MutableStateFlow(initial)
    scope.launch { stored.collect { value.value = it } }
    return SettingValue(value.asStateFlow()) { on ->
        value.value = on
        scope.launch { save(on) }
    }
}
