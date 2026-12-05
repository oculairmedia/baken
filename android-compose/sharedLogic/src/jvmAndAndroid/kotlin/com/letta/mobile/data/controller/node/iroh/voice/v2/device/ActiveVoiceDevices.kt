package com.letta.mobile.data.controller.node.iroh.voice.v2.device

import com.letta.mobile.data.voice.host.v2.DeviceStanding
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Host-only ownership state. Callers must supply the authenticated connection's endpoint identity. */
internal class ActiveVoiceDevices {
    private val clock = TimeSource.Monotonic.markNow()
    private var owner: String? = null
    private var epoch = 0L
    private var graceDeadline: Duration? = null

    /** Returns the ownership epoch, or null when selection must return standby. */
    @Synchronized
    fun select(peer: String, takeover: Boolean, now: Duration = clock.elapsedNow()): Long? {
        require(peer.isNotBlank())
        expire(now)
        if (owner == peer) {
            graceDeadline = null
            return epoch
        }
        if (owner != null && !takeover) return null
        owner = peer
        graceDeadline = null
        return ++epoch
    }

    @Synchronized
    fun connectionClosed(peer: String, now: Duration = clock.elapsedNow()) {
        expire(now)
        if (owner == peer && graceDeadline == null) graceDeadline = now + 20.seconds
    }

    @Synchronized
    fun reconnected(peer: String, now: Duration = clock.elapsedNow()) {
        expire(now)
        if (owner == peer) graceDeadline = null
    }

    @Synchronized
    fun stand(peer: String, now: Duration = clock.elapsedNow()): DeviceStanding {
        expire(now)
        return when (owner) {
            null -> DeviceStanding.NONE
            peer -> DeviceStanding.ACTIVE
            else -> DeviceStanding.STANDBY
        }
    }

    @Synchronized
    fun isActive(peer: String, held: Long, now: Duration = clock.elapsedNow()): Boolean {
        expire(now)
        return owner == peer && epoch == held
    }

    @Synchronized
    fun release(peer: String, now: Duration = clock.elapsedNow()): Boolean {
        expire(now)
        if (owner != peer) return false
        clear()
        return true
    }

    private fun expire(now: Duration) {
        if (graceDeadline?.let { now >= it } == true) clear()
    }

    private fun clear() {
        owner = null
        graceDeadline = null
        epoch++
    }
}
