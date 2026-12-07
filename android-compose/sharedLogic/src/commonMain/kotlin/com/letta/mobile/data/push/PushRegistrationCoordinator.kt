package com.letta.mobile.data.push

import com.letta.mobile.data.node.carrier.NodePeerIdentity
import com.letta.mobile.data.push.wire.WebPushConfigResponse
import com.letta.mobile.data.push.wire.WebPushSubscriptionRequest
import com.letta.mobile.data.push.wire.WebPushWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A connected authenticated graph, pinned for the whole registration exchange. */
class PushHostConnection(
    val host: NodePeerIdentity,
    val capabilities: Set<String>,
    val client: IrohAdminRpcPushClient,
) {
    internal val advertisesPush: Boolean get() = WebPushWire.CAPABILITY in capabilities
}

/** Synchronizes the current saved host and distributor without creating a separate connection. */
class PushRegistrationCoordinator(
    private val store: PushRegistrationStore,
    private val registrar: PushTransportRegistrar,
    private val newInstance: () -> PushInstance,
) {
    private val mutex = Mutex()
    private val mutableStatus = MutableStateFlow<PushTransportStatus>(PushTransportStatus.Resolving)
    val status = mutableStatus.asStateFlow()

    /** A cold ingress needs a still-saved host and the exact host-acknowledged instance. */
    fun accepts(host: NodePeerIdentity?, instance: PushInstance): Boolean {
        val saved = store.read()
        return host != null && saved.enabled && saved.registrations[host.value]?.accepts(instance.value) == true
    }

    /** Returns an ID, even if multiple distributors have the same display name. */
    fun selectedDistributorId(host: NodePeerIdentity?): String? {
        val current = store.read()
        return host?.value?.let(current.registrations::get)?.distributor?.id ?: current.distributorId
    }

    /** Withdraws removed hosts and refreshes the active host when an authenticated connection exists. */
    suspend fun synchronize(host: NodePeerIdentity?, savedHosts: Set<NodePeerIdentity>, connection: PushHostConnection?) = mutex.withLock {
        val saved = store.read()
        if (mutableStatus.value == PushTransportStatus.Resolving) {
            resolveInitialStatus(saved, host?.takeIf { it in savedHosts })
        }
        val removed = saved.registrations - savedHosts.map(NodePeerIdentity::value).toSet()
        if (removed.isNotEmpty()) {
            store.save(PushRegistrationState(saved.enabled, saved.distributorId, saved.registrations - removed.keys))
            removed.values.forEach { registration ->
                connection?.takeIf { it.host.value == registration.host }?.let { attempt { it.client.delete() } }
                attempt { registrar.unregister(PushInstance(registration.instance)) }
            }
        }
        refresh(host, connection)
    }

    private fun resolveInitialStatus(saved: PushRegistrationState, host: NodePeerIdentity?) {
        // Decide from durable state before any host RPC or distributor cleanup can delay startup.
        val existing = host?.takeIf { saved.enabled }?.value?.let(saved.registrations::get)
        mutableStatus.value = existing?.activeStatus ?: PushTransportStatus.Unconfigured
    }

    private suspend fun refresh(host: NodePeerIdentity?, connection: PushHostConnection?) {
        val saved = store.read()
        if (!saved.enabled || host == null) {
            mutableStatus.value = PushTransportStatus.Unconfigured
            return
        }
        val existing = saved.registrations[host.value]
        if (connection?.host != host) {
            mutableStatus.value = existing?.activeStatus ?: PushTransportStatus.Unconfigured
            return
        }
        refreshConnected(connection, existing)
    }

    private suspend fun refreshConnected(connection: PushHostConnection, existing: PushRegistration?) {
        val config = if (connection.advertisesPush) {
            attempt { connection.client.config() } ?: run {
                mutableStatus.value = existing?.activeStatus
                    ?: PushTransportStatus.Unavailable("Could not check host push support.")
                return
            }
        } else null
        if (config?.canRegister() == true) {
            configure(connection, existing, config)
        } else {
            retire(existing)
            mutableStatus.value = PushTransportStatus.HostUnsupported("This host does not support Web Push.")
        }
    }

    private suspend fun configure(connection: PushHostConnection, existing: PushRegistration?, config: WebPushConfigResponse) {
        val saved = store.read()
        val distributor = selectPushDistributor(registrar.availableDistributors(), saved.distributorId, registrar.defaultDistributorId())
        if (distributor == null) {
            retire(existing)
            mutableStatus.value = PushTransportStatus.Unavailable("No push distributor is available.")
            return
        }
        if (existing?.matches(config.vapidPublicKey, distributor) == true) {
            if (existing.endpoint != null) acknowledge(connection, existing)
            else register(existing)
            return
        }
        retire(existing)
        // UnifiedPush uses one app-wide distributor; its switch also invalidates other hosts' old instances.
        store.read().registrations.values.filter { it.distributor.id != distributor.id }.forEach {
            retire(it)
        }
        val registration = PushRegistration(connection.host.value, newInstance().value, config.vapidPublicKey, distributor)
        store.save(store.read().replace(connection.host.value, registration))
        register(registration)
    }

    private suspend fun retire(registration: PushRegistration?) {
        if (registration == null) return
        store.save(store.read().replace(registration.host, null))
        attempt { registrar.unregister(PushInstance(registration.instance)) }
    }

    private suspend fun register(registration: PushRegistration) {
        mutableStatus.value = PushTransportStatus.Registering
        if (attempt { registrar.register(registration.distributor, registration.vapid, PushInstance(registration.instance)) } == null) {
            mutableStatus.value = PushTransportStatus.Unavailable("Could not register the push distributor.")
        }
    }

    /** Saves a replacement endpoint before attempting an upload; a disconnected host can retry it later. */
    suspend fun endpoint(instance: PushInstance, endpoint: WebPushSubscriptionRequest?, activeHost: NodePeerIdentity?) =
        mutex.withLock {
            val saved = store.read()
            val previous = saved.registrations.values.firstOrNull { it.instance == instance.value } ?: return@withLock
            if (!saved.enabled) return@withLock
            val updated = previous.withEndpoint(endpoint)
            store.save(saved.replace(previous.host, updated))
            if (activeHost?.value == previous.host) {
                mutableStatus.value = if (endpoint == null) {
                    PushTransportStatus.Unavailable("This distributor did not supply encryption keys.")
                } else PushTransportStatus.Registering
            }
        }

    private suspend fun acknowledge(connection: PushHostConnection, registration: PushRegistration) {
        val endpoint = registration.endpoint ?: return
        try {
            connection.client.set(endpoint)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: PushEndpointRejected) {
            // A re-sync can retry this endpoint, but it is unusable until the host acknowledges it.
            store.save(store.read().replace(connection.host.value, registration.withEndpoint(endpoint)))
            mutableStatus.value = PushTransportStatus.Unavailable("The host rejected the current push endpoint.")
            return
        } catch (_: Exception) {
            mutableStatus.value = registration.activeStatus
                ?: PushTransportStatus.Unavailable("The host has not confirmed notification delivery.")
            return
        }
        val acknowledged = registration.acknowledge()
        store.save(store.read().replace(connection.host.value, acknowledged))
        mutableStatus.value = checkNotNull(acknowledged.activeStatus)
    }

    /** A temporary distributor outage enables fallback without destroying the registration. */
    suspend fun temporarilyUnavailable(instance: PushInstance, activeHost: NodePeerIdentity?) = mutex.withLock {
        val saved = store.read()
        val registration = saved.registrations.values.firstOrNull { it.instance == instance.value } ?: return@withLock
        store.save(saved.replace(registration.host, registration.withEndpoint(null)))
        if (registration.host == activeHost?.value) {
            mutableStatus.value = PushTransportStatus.Unavailable("The distributor is temporarily unavailable.")
        }
    }

    /** Invalidates only the current instance, so a late distributor event cannot revoke its replacement. */
    suspend fun lost(instance: PushInstance, activeHost: NodePeerIdentity?, connection: PushHostConnection?) = mutex.withLock {
        val saved = store.read()
        val previous = saved.registrations.values.firstOrNull { it.instance == instance.value } ?: return@withLock
        retire(previous)
        connection?.takeIf { it.host.value == previous.host }?.let { attempt { it.client.delete() } }
        if (activeHost?.value == previous.host) {
            mutableStatus.value = PushTransportStatus.Unavailable("The distributor registration is unavailable.")
        }
    }

    /** Persists the user's distributor choice. */
    suspend fun select(distributor: PushDistributorInfo) = mutex.withLock {
        val saved = store.read()
        val retained = saved.registrations.filterValues { it.distributor.id == distributor.id }
        store.save(PushRegistrationState(saved.enabled, distributor.id, retained))
        (saved.registrations - retained.keys).values.forEach { attempt { registrar.unregister(PushInstance(it.instance)) } }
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
            if (connection != null && connection.host.value in saved.registrations) attempt { connection.client.delete() }
            saved.registrations.values.forEach { attempt { registrar.unregister(PushInstance(it.instance)) } }
        }
    }
}

private fun WebPushConfigResponse.canRegister(): Boolean = supported && vapidPublicKey.isNotBlank()

private suspend fun <T : Any> attempt(block: suspend () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
