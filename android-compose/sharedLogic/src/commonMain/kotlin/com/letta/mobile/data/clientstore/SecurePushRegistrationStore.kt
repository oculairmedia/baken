package com.letta.mobile.data.clientstore

import com.letta.mobile.data.push.PushRegistrationState
import com.letta.mobile.data.push.PushRegistrationStore
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.storage.SecureSettingsStore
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
