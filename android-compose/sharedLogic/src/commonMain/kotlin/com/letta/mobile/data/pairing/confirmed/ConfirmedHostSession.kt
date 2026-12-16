package com.letta.mobile.data.pairing.confirmed

import com.letta.mobile.data.transport.identity.TransportPeerId
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * One successful pairing with [nodeId] at [dialAddress]. Its object identity distinguishes
 * successive confirmations even when the public endpoint is unchanged.
 */
class ConfirmedHost internal constructor(val nodeId: TransportPeerId, val dialAddress: String)

/**
 * In-memory confirmations for one client session. Only an authenticated pairing that also
 * finished saving can publish a host. Loading settings never restores confirmations.
 */
class ConfirmedHostSession {
    private class Snapshot(val deviceId: TransportPeerId?, val hosts: Map<TransportPeerId, ConfirmedHost>)

    private val lock = SynchronizedObject()
    private val pending = mutableMapOf<TransportPeerId, Attempt>()
    private val snapshot = MutableStateFlow(Snapshot(null, emptyMap()))
    private var browserLogin: BrowserLogin? = null

    /** Observe confirmations keyed by full endpoint id for this exact local signing identity. */
    fun observe(deviceId: TransportPeerId): Flow<Map<TransportPeerId, ConfirmedHost>> = snapshot.map {
        if (it.deviceId == deviceId) it.hosts.toMap() else emptyMap()
    }.distinctUntilChanged()

    /** Check both distinct receipts against one snapshot, including each pairing generation. */
    fun isCurrent(deviceId: TransportPeerId, primary: ConfirmedHost, target: ConfirmedHost): Boolean {
        val current = snapshot.value
        return current.deviceId == deviceId && primary.nodeId != target.nodeId &&
            current.hosts[primary.nodeId] === primary && current.hosts[target.nodeId] === target
    }

    /** Withdraw this endpoint and fence any confirmation already in progress for it. */
    fun forget(nodeId: TransportPeerId) {
        synchronized(lock) {
            val endpoint = TransportPeerId(nodeId.value.lowercase())
            pending.remove(endpoint)
            val current = snapshot.value
            if (endpoint in current.hosts) {
                snapshot.value = Snapshot(current.deviceId, current.hosts - endpoint)
            }
        }
    }

    /** Withdraw all endpoints and invalidate every outstanding confirmation. */
    fun clear() {
        synchronized(lock) { resetLocked() }
    }

    private fun resetLocked() {
        pending.clear()
        browserLogin = null
        snapshot.value = Snapshot(null, emptyMap())
    }

    /** A new QR login supersedes an unfinished one even if a different host responds. */
    internal class BrowserLogin

    internal fun newBrowserLogin(): BrowserLogin = synchronized(lock) {
        BrowserLogin().also { browserLogin = it }
    }

    internal fun begin(nodeId: TransportPeerId, login: BrowserLogin? = null): Attempt = synchronized(lock) {
        check(login == null || browserLogin === login)
        Attempt(nodeId, login).also { pending[nodeId] = it }
    }

    /** An identity read that started before another pairing settled must not retire its receipts. */
    internal fun identityObserver(): (TransportPeerId?) -> Unit {
        val before = snapshot.value
        return { observed ->
            synchronized(lock) {
                if (snapshot.value === before && before.deviceId != null && before.deviceId != observed) {
                    resetLocked()
                }
            }
        }
    }

    internal inner class Attempt(private val nodeId: TransportPeerId, private val login: BrowserLogin?) {
        private var signer: TransportPeerId? = null

        private fun current() = pending[nodeId] === this && (login == null || browserLogin === login)

        /** Check the actual signing key against a fresh read at every write boundary. */
        internal fun owns(signedBy: TransportPeerId, currentId: TransportPeerId?): Boolean = synchronized(lock) {
            if (!current()) return@synchronized false
            val previous = snapshot.value.deviceId
            if (signedBy != currentId || signedBy.value.isBlank() || (signer != null && signer != signedBy)) {
                if (previous != currentId) resetLocked()
                return@synchronized false
            }
            signer = signedBy
            if (previous != signedBy) {
                if (previous != null) {
                    pending.clear()
                    pending[nodeId] = this
                    browserLogin = login
                }
                snapshot.value = Snapshot(signedBy, emptyMap())
            }
            current()
        }

        /** The web backend is activated synchronously only after successful storage and identity checks. */
        internal fun confirm(host: ConfirmedHost, activate: () -> Unit = {}): Boolean = synchronized(lock) {
            val before = snapshot.value
            if (!current() || host.nodeId != nodeId || signer == null || signer != before.deviceId) {
                return@synchronized false
            }
            activate()
            if (!current() || snapshot.value !== before) return@synchronized false
            pending.remove(nodeId)
            snapshot.value = Snapshot(before.deviceId, before.hosts + (nodeId to host))
            true
        }

        internal fun close() {
            synchronized(lock) {
                if (pending[nodeId] === this) pending.remove(nodeId)
            }
        }
    }
}
