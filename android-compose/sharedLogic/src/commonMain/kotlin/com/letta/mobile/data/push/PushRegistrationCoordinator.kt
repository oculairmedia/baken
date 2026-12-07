package com.letta.mobile.data.push

import com.letta.mobile.data.push.wire.WebPushSubscriptionRequest
import com.letta.mobile.data.push.wire.WebPushWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A connected authenticated graph, pinned for the whole registration exchange. */
class PushHostConnection(
    val host: String,
    val capabilities: Set<String>,
    val client: IrohAdminRpcPushClient,
)

/** Synchronizes the current saved host and distributor without creating a separate connection. */
class PushRegistrationCoordinator(
    private val store: PushRegistrationStore,
    private val registrar: PushTransportRegistrar,
    private val newInstance: () -> String,
) {
    private val mutex = Mutex()
    private val mutableStatus = MutableStateFlow<PushTransportStatus>(PushTransportStatus.Unconfigured)
    val status = mutableStatus.asStateFlow()

    /** A cold ingress needs a still-saved host and the exact host-acknowledged instance. */
    fun accepts(host: String?, instance: String): Boolean {
        val saved = store.read()
        return host != null && saved.enabled && saved.registrations[host]?.accepts(instance) == true
    }

    /** Returns an ID, even if multiple distributors have the same display name. */
    fun selectedDistributorId(host: String?): String? {
        val current = store.read()
        return host?.let(current.registrations::get)?.distributor?.id ?: current.distributorId
    }

    /** Withdraws removed hosts and refreshes the active host when an authenticated connection exists. */
    suspend fun synchronize(host: String?, savedHosts: Set<String>, connection: PushHostConnection?) = mutex.withLock {
        val saved = store.read()
        val removed = saved.registrations - savedHosts
        if (removed.isNotEmpty()) {
            store.save(PushRegistrationState(saved.enabled, saved.distributorId, saved.registrations - removed.keys))
            removed.forEach { (_, registration) ->
                if (connection?.host == registration.host) attempt { connection.client.delete() }
                attempt { registrar.unregister(registration.instance) }
            }
        }
        refresh(host, connection)
    }

    private suspend fun refresh(host: String?, connection: PushHostConnection?) {
        val saved = store.read()
        if (!saved.enabled || host == null) {
            mutableStatus.value = PushTransportStatus.Unconfigured
            return
        }
        val existing = saved.registrations[host]
        if (connection?.host != host) {
            mutableStatus.value = existing?.activeStatus() ?: PushTransportStatus.Unconfigured
            return
        }
        if (WebPushWire.CAPABILITY !in connection.capabilities) {
            retire(host, existing)
            mutableStatus.value = PushTransportStatus.HostUnsupported("This host does not support Web Push.")
            return
        }
        val config = attempt { connection.client.config() }
        if (config == null) {
            mutableStatus.value = existing?.activeStatus() ?: PushTransportStatus.Unavailable("Could not check host push support.")
            return
        }
        if (!config.supported || config.vapidPublicKey.isBlank()) {
            retire(host, existing)
            mutableStatus.value = PushTransportStatus.HostUnsupported("This host does not support Web Push.")
            return
        }
        configure(connection, existing, config.vapidPublicKey)
    }

    private suspend fun configure(connection: PushHostConnection, existing: PushRegistration?, vapid: String) {
        val saved = store.read()
        val distributor = selectPushDistributor(registrar.availableDistributors(), saved.distributorId, registrar.defaultDistributorId())
        if (distributor == null) {
            retire(connection.host, existing)
            unavailable("No push distributor is available.")
            return
        }
        if (existing != null && existing.vapid == vapid && existing.distributor.id == distributor.id) {
            if (existing.endpoint != null) acknowledge(connection, existing)
            else register(existing)
            return
        }
        retire(connection.host, existing)
        // UnifiedPush uses one app-wide distributor; its switch also invalidates other hosts' old instances.
        store.read().registrations.values.filter { it.distributor.id != distributor.id }.forEach {
            retire(it.host, it)
        }
        val registration = PushRegistration(connection.host, newInstance(), vapid, distributor)
        store.save(store.read().replace(connection.host, registration))
        register(registration)
    }

    private suspend fun retire(host: String, registration: PushRegistration?) {
        if (registration == null) return
        store.save(store.read().replace(host, null))
        attempt { registrar.unregister(registration.instance) }
    }

    private suspend fun register(registration: PushRegistration) {
        mutableStatus.value = PushTransportStatus.Registering
        if (attempt { registrar.register(registration.distributor.id, registration.vapid, registration.instance) } == null) {
            unavailable("Could not register the push distributor.")
        }
    }

    /** Saves a replacement endpoint before attempting an upload; a disconnected host can retry it later. */
    suspend fun endpoint(instance: String, endpoint: WebPushSubscriptionRequest?, activeHost: String?) =
        mutex.withLock {
            val saved = store.read()
            val previous = saved.registrations.values.firstOrNull { it.instance == instance } ?: return@withLock
            if (!saved.enabled) return@withLock
            val updated = previous.withEndpoint(endpoint)
            store.save(saved.replace(previous.host, updated))
            if (activeHost == previous.host) {
                if (endpoint == null) unavailable("This distributor did not supply encryption keys.")
                else mutableStatus.value = PushTransportStatus.Registering
            }
        }

    private suspend fun acknowledge(connection: PushHostConnection, registration: PushRegistration) {
        val endpoint = registration.endpoint ?: return
        val confirmed = attempt {
            try {
                connection.client.set(endpoint)
                true
            } catch (_: PushEndpointRejected) {
                // A later re-sync can retry this endpoint, but it cannot receive push until the host acknowledges it.
                store.save(store.read().replace(connection.host, registration.withEndpoint(endpoint)))
                unavailable("The host rejected the current push endpoint.")
                false
            }
        }
        if (confirmed == false) return
        if (confirmed == null) {
            mutableStatus.value = registration.activeStatus()
                ?: PushTransportStatus.Unavailable("The host has not confirmed notification delivery.")
            return
        }
        val acknowledged = registration.acknowledge()
        store.save(store.read().replace(connection.host, acknowledged))
        mutableStatus.value = checkNotNull(acknowledged.activeStatus())
    }

    /** A temporary distributor outage enables fallback without destroying the registration. */
    suspend fun temporarilyUnavailable(instance: String, activeHost: String?) = mutex.withLock {
        val saved = store.read()
        val registration = activeHost?.let(saved.registrations::get) ?: return@withLock
        if (registration.instance != instance) return@withLock
        store.save(saved.replace(registration.host, registration.withEndpoint(null)))
        unavailable("The distributor is temporarily unavailable.")
    }

    /** Invalidates only the current instance, so a late distributor event cannot revoke its replacement. */
    suspend fun lost(instance: String, activeHost: String?, connection: PushHostConnection?) = mutex.withLock {
        val saved = store.read()
        val previous = saved.registrations.values.firstOrNull { it.instance == instance } ?: return@withLock
        retire(previous.host, previous)
        if (connection?.host == previous.host) attempt { connection.client.delete() }
        if (activeHost == previous.host) unavailable("The distributor registration is unavailable.")
    }

    /** Persists the user's distributor choice. */
    suspend fun select(distributorId: String) = mutex.withLock {
        if (registrar.availableDistributors().none { it.id == distributorId }) return@withLock
        val saved = store.read()
        val retained = saved.registrations.filterValues { it.distributor.id == distributorId }
        store.save(PushRegistrationState(saved.enabled, distributorId, retained))
        (saved.registrations - retained.keys).values.forEach { attempt { registrar.unregister(it.instance) } }
        if (retained.size != saved.registrations.size) mutableStatus.value = PushTransportStatus.Registering
    }

    /** Disabling immediately fences every previously acknowledged instance. */
    suspend fun setEnabled(enabled: Boolean, connection: PushHostConnection?) = mutex.withLock {
        val saved = store.read()
        if (saved.enabled == enabled) return@withLock
        val records = if (enabled) saved.registrations else emptyMap()
        store.save(PushRegistrationState(enabled, saved.distributorId, records))
        if (!enabled) {
            mutableStatus.value = PushTransportStatus.Unconfigured
            if (connection != null && connection.host in saved.registrations) attempt { connection.client.delete() }
            saved.registrations.values.forEach { attempt { registrar.unregister(it.instance) } }
        }
    }

    private fun PushRegistration.activeStatus(): PushTransportStatus.Active? =
        if (acknowledged && endpoint != null) PushTransportStatus.Active(distributor.label, distributor.isEmbeddedFcm) else null

    private fun unavailable(reason: String) {
        mutableStatus.value = PushTransportStatus.Unavailable(reason)
    }
}

private suspend fun <T : Any> attempt(block: suspend () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
