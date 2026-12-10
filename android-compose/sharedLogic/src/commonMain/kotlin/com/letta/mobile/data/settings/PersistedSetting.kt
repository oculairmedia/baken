package com.letta.mobile.data.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.io.IOException

/**
 * A switch kept in [stored]: it shows [initial] until the stored value arrives; a write applies at once
 * and is saved with [save] in this scope. A save that fails with an [IOException] puts the switch back
 * to the stored value, so it never shows a choice that was not kept, and goes to [onSaveFailed].
 */
internal fun CoroutineScope.persistedSetting(
    initial: Boolean,
    stored: Flow<Boolean>,
    onSaveFailed: (IOException) -> Unit,
    save: suspend (Boolean) -> Unit,
): SettingValue<Boolean> {
    val kept = MutableStateFlow(initial)
    val shown = MutableStateFlow(initial)
    launch {
        stored.collect { value ->
            kept.value = value
            shown.value = value
        }
    }
    return SettingValue(shown.asStateFlow()) { on ->
        shown.value = on
        launch {
            try {
                save(on)
            } catch (failure: IOException) {
                shown.value = kept.value
                onSaveFailed(failure)
            }
        }
    }
}
