package ca.oculair.baken.data.clientstore

import ca.oculair.baken.data.push.policy.BackgroundPushPreference
import ca.oculair.baken.data.storage.SecureSettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The local delivery mode must be available even when the phone cannot reach its paired host. */
class BackgroundPushPreferences(private val store: SecureSettingsStore) {
    private val key = ClientStoreEntries.AndroidPushPreference.storageKey
    private val current = MutableStateFlow(
        BackgroundPushPreference.entries.firstOrNull { it.name == store.getString(key) } ?: BackgroundPushPreference.Auto,
    )
    val preference = current.asStateFlow()

    fun set(preference: BackgroundPushPreference) {
        store.putDurableString(key, preference.name)
        current.value = preference
    }
}
