package ca.oculair.baken.data.clientstore

import ca.oculair.baken.data.push.PushRegistrationState
import ca.oculair.baken.data.push.PushRegistrationStore
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.storage.SecureSettingsStore
import kotlinx.serialization.encodeToString

/**
 * Keeps the device's distributor association in encrypted settings so cold receipt can check the
 * last durable host acknowledgement before a connection exists.
 */
class SecurePushRegistrationStore(private val settings: SecureSettingsStore) : PushRegistrationStore {
    override fun read(): PushRegistrationState = settings.getString(ClientStoreEntries.AndroidPushRegistration.name)?.let {
        runCatching { LettaJson.persisted.decodeFromString<PushRegistrationState>(it) }.getOrNull()
    } ?: PushRegistrationState()

    override fun save(state: PushRegistrationState) {
        settings.putDurableString(ClientStoreEntries.AndroidPushRegistration.name, LettaJson.persisted.encodeToString(state))
    }
}
