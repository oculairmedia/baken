package com.letta.mobile.data.push

import com.letta.mobile.data.storage.SecureSettingsStore
import kotlinx.serialization.Serializable
import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.encodeToString

/** Storage for distributor associations, including the host acknowledgement used on cold receipt. */
class PushRegistrationStore(private val settings: SecureSettingsStore) {
    /** Reads the saved state; an unreadable association cannot authorize delivery. */
    fun read(): PushRegistrationState =
        settings.getString(KEY)?.let { runCatching { LettaJson.persisted.decodeFromString<PushRegistrationState>(it) }.getOrNull() }
            ?: PushRegistrationState()

    /** Confirms persistence before an association is eligible to authorize delivery. */
    fun save(state: PushRegistrationState) = settings.putDurableString(KEY, LettaJson.persisted.encodeToString(state))

    private companion object {
        const val KEY = "android.web_push.v1"
    }
}

/** Persisted registration state. Its string representation never contains endpoint credentials. */
@Serializable
class PushRegistrationState(
    val enabled: Boolean = true,
    val distributorId: String? = null,
    val registrations: Map<String, PushRegistration> = emptyMap(),
) {
    /** Pins the change to this host while retaining other saved hosts. */
    fun replace(host: String, registration: PushRegistration?): PushRegistrationState {
        val next = if (registration == null) registrations - host else registrations + (host to registration)
        return PushRegistrationState(enabled, distributorId, next)
    }
}
