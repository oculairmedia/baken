package com.letta.mobile.data.push

import kotlinx.serialization.Serializable

/** Storage for distributor associations, including the host acknowledgement used on cold receipt. */
interface PushRegistrationStore {
    /** Reads the saved state; an unreadable association cannot authorize delivery. */
    fun read(): PushRegistrationState

    /** Confirms persistence before an association is eligible to authorize delivery. */
    fun save(state: PushRegistrationState)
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
