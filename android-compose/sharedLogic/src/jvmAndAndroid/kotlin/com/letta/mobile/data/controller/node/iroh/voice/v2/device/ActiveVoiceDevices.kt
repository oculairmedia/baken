package com.letta.mobile.data.controller.node.iroh.voice.v2.device

import com.letta.mobile.data.voice.host.v2.DeviceChangeReason
import com.letta.mobile.data.voice.host.v2.DeviceStanding
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** A change of one device's standing, to tell that device: its new [standing], why, and the fencing epoch it belongs to. */
internal class DeviceTransition(
    /** The paired peer (authenticated endpoint id) the change is for. */
    val peer: String,
    /** Its standing now. */
    val standing: DeviceStanding,
    /** Why it changed. */
    val reason: DeviceChangeReason,
    /** The epoch of the change. */
    val epoch: Long,
) {
    override fun toString(): String = "DeviceTransition(standing=$standing, reason=$reason, epoch=$epoch)"
}

/** Delivers [DeviceTransition]s to devices; best effort, never blocks, never throws into the registry. */
internal fun interface DeviceEventSink {
    /** Tells [transition]'s device. */
    fun deliver(transition: DeviceTransition)
}

/** Where one device stands, as [ActiveVoiceDevices.stand] reports it. */
internal sealed interface DeviceStand {
    /** The wire standing. */
    val standing: DeviceStanding

    /** The device is the active one, at [epoch]. */
    data class Active(val epoch: Long) : DeviceStand {
        override val standing: DeviceStanding get() = DeviceStanding.ACTIVE
    }

    /** Another device is active. */
    data object Standby : DeviceStand {
        override val standing: DeviceStanding get() = DeviceStanding.STANDBY
    }

    /** No device is active. */
    data object NoneActive : DeviceStand {
        override val standing: DeviceStanding get() = DeviceStanding.NONE
    }
}

/**
 * The host's one active voice device, keyed by the paired peer (the endpoint id the serving connection authenticated, never a
 * request parameter). Only the active device's turns and calls are served; every other device is on standby.
 *
 * Liveness is the connection: when the active peer's connection ends ([connectionClosed]) it stays active for
 * [HostVoiceV2Wire.DEVICE_GRACE_MS] and is then no longer active unless it came back (any read of its standing by the same peer
 * within the grace keeps it). There is no lease or heartbeat. Each change of the active device bumps a fencing epoch; the
 * displaced and selected devices are told through [sink], and [onStopped] listeners hear the epoch a device stopped holding.
 * Every method is atomic with respect to the others.
 */
internal class ActiveVoiceDevices(
    private val sink: DeviceEventSink = DeviceEventSink { },
    private val grace: Duration = HostVoiceV2Wire.DEVICE_GRACE_MS.milliseconds,
    private val now: () -> Duration = TimeSource.Monotonic.markNow()::elapsedNow,
) {
    private val lock = Any()
    private var owner: String? = null
    private var epoch = 0L
    private var graceEnds: Duration? = null
    private val stopped = CopyOnWriteArrayList<(peer: String, epoch: Long) -> Unit>()

    /** Hears each time a peer stops being active, with the epoch it held; called once per change, outside the lock. */
    fun onStopped(listener: (peer: String, epoch: Long) -> Unit) {
        stopped += listener
    }

    /**
     * Makes [peer] the active device and returns its epoch, or null when another device is active and [takeover] is false.
     * Selecting the device that is already active keeps its epoch and tells nobody.
     */
    fun select(peer: String, takeover: Boolean): Long? {
        require(peer.isNotBlank()) { "A voice device needs a peer identity." }
        val changes = Changes()
        val granted = synchronized(lock) {
            expireLocked(changes)
            when {
                owner == peer -> epoch.also { graceEnds = null }
                owner != null && !takeover -> null
                else -> {
                    val previous = owner
                    epoch++
                    if (previous != null) changes.displaced(previous, epoch - 1, epoch)
                    owner = peer
                    graceEnds = null
                    changes.selected(peer, epoch)
                    epoch
                }
            }
        }
        changes.announce()
        return granted
    }

    /** [peer] stops being the active device, if it is. True when it was. */
    fun release(peer: String): Boolean {
        val changes = Changes()
        val released = synchronized(lock) {
            expireLocked(changes)
            if (owner != peer) return@synchronized false
            changes.stopped(peer, epoch, DeviceChangeReason.RELEASED)
            clearLocked()
            true
        }
        changes.announce()
        return released
    }

    /** [peer]'s connection ended: if it is active, its grace starts. */
    fun connectionClosed(peer: String) {
        val changes = Changes()
        synchronized(lock) {
            expireLocked(changes)
            if (owner == peer && graceEnds == null) graceEnds = now() + grace
        }
        changes.announce()
    }

    /** Where [peer] stands now. The active peer asking again within its grace is back, and keeps its standing. */
    fun stand(peer: String): DeviceStand {
        val changes = Changes()
        val stand = synchronized(lock) {
            expireLocked(changes)
            when (owner) {
                null -> DeviceStand.NoneActive
                peer -> DeviceStand.Active(epoch).also { graceEnds = null }
                else -> DeviceStand.Standby
            }
        }
        changes.announce()
        return stand
    }

    /** Whether [peer] is active at exactly [held]: the fence a call or a turn checks before acting. */
    fun isActive(peer: String, held: Long): Boolean {
        val changes = Changes()
        val active = synchronized(lock) {
            expireLocked(changes)
            owner == peer && epoch == held
        }
        changes.announce()
        return active
    }

    private fun expireLocked(changes: Changes) {
        val ends = graceEnds ?: return
        val peer = owner ?: return
        if (now() < ends) return
        changes.stopped(peer, epoch, DeviceChangeReason.DISCONNECTED)
        clearLocked()
    }

    private fun clearLocked() {
        owner = null
        graceEnds = null
        epoch++
    }

    /** What one call changed; told after the lock is released, so a listener never runs under it. */
    private inner class Changes {
        private val transitions = mutableListOf<DeviceTransition>()
        private val ended = mutableListOf<Pair<String, Long>>()

        fun displaced(peer: String, held: Long, next: Long) {
            ended += peer to held
            transitions += DeviceTransition(peer, DeviceStanding.STANDBY, DeviceChangeReason.TAKEN_OVER, next)
        }

        fun selected(peer: String, granted: Long) {
            transitions += DeviceTransition(peer, DeviceStanding.ACTIVE, DeviceChangeReason.SELECTED, granted)
        }

        fun stopped(peer: String, held: Long, reason: DeviceChangeReason) {
            ended += peer to held
            transitions += DeviceTransition(peer, DeviceStanding.NONE, reason, held + 1)
        }

        fun announce() {
            ended.forEach { (peer, held) -> stopped.forEach { listener -> runCatching { listener(peer, held) } } }
            transitions.forEach { transition -> runCatching { sink.deliver(transition) } }
        }
    }
}
