package com.letta.mobile.data.controller.node.iroh.voice.v2.device

import com.letta.mobile.data.voice.host.v2.DeviceChangeReason
import com.letta.mobile.data.voice.host.v2.DeviceStanding
import com.letta.mobile.data.voice.host.v2.PairedPeerId

/** A change to tell one device about. */
internal class DeviceTransition(
    /** The device the event is for. */
    val peer: PairedPeerId,
    /** Its new standing: [DeviceStanding.ACTIVE] (selected) or [DeviceStanding.STANDBY] (another device took over). */
    val standing: DeviceStanding,
    /** Why its standing changed. */
    val reason: DeviceChangeReason,
    /** The epoch the change belongs to; host-internal, never sent (the contract has no epoch on the wire). */
    val epoch: Long,
)

/** Delivers [DeviceTransition]s to devices; best effort, never blocks, never throws into the registry. */
internal fun interface DeviceEventSink {
    /** Tells [transition]'s device. */
    fun deliver(transition: DeviceTransition)

    /** Shared sinks. */
    companion object {
        /** A sink that drops every event: a host with no push channel (state stays readable through status). */
        val None: DeviceEventSink = DeviceEventSink { }
    }
}

/** Where one device stands, as [ActiveVoiceDevices.stand] reports it. */
internal sealed interface DeviceStand {
    /** The device is the active one, at [epoch]. */
    data class Active(val epoch: Long) : DeviceStand

    /** Another device is active. */
    data object Standby : DeviceStand

    /** No device is active. */
    data object NoneActive : DeviceStand
}

/**
 * The host's one active voice device, keyed by the paired peer (the endpoint id the serving connection
 * authenticated, never a request parameter). Only the active device's wake turns and calls are served; any
 * other armed device is on standby and stays silent.
 *
 * Liveness is the connection's: the host tells the registry through [connectionClosed] when a peer's
 * connection ends, and that peer stops being active. There is no lease, heartbeat or timer, and nothing
 * for the client to renew. Each change of the active device bumps a fencing epoch; a displaced device is
 * told [DeviceStanding.STANDBY] (reason [DeviceChangeReason.TAKEN_OVER]) and the new one
 * [DeviceStanding.ACTIVE] (reason [DeviceChangeReason.SELECTED]), through the sink.
 *
 * All methods are atomic with respect to each other.
 */
internal interface ActiveVoiceDevices {
    /**
     * Makes [peer] the active device (an explicit takeover) and returns its epoch. Selecting the device that
     * is already active changes nothing: same epoch, no event. Any other active device is displaced.
     */
    fun select(peer: PairedPeerId): Long

    /** [peer] stops being active, if it is; otherwise nothing changes. True when it was active. */
    fun release(peer: PairedPeerId): Boolean

    /** The peer's connection ended: the same as [release]. */
    fun connectionClosed(peer: PairedPeerId): Boolean

    /** Where [peer] stands now. */
    fun stand(peer: PairedPeerId): DeviceStand

    /** Whether [peer] is active at exactly [epoch]: the fence a call, a turn or a stream checks before acting. */
    fun isActive(peer: PairedPeerId, epoch: Long): Boolean

    /**
     * Hears each time a peer stops being active (displaced, released, or its connection ended), with the epoch it held.
     * Called after the change, outside the registry's lock, once per change; must not block.
     */
    fun onStopped(listener: (peer: PairedPeerId, epoch: Long) -> Unit)
}

/** The registry in memory: the host's state is its connections, so nothing is persisted. */
internal class InMemoryActiveVoiceDevices(private val sink: DeviceEventSink = DeviceEventSink.None) : ActiveVoiceDevices {
    private val lock = Any()
    private var owner: PairedPeerId? = null
    private var epoch = 0L
    private val stopped = java.util.concurrent.CopyOnWriteArrayList<(PairedPeerId, Long) -> Unit>()

    override fun onStopped(listener: (peer: PairedPeerId, epoch: Long) -> Unit) {
        stopped += listener
    }

    override fun select(peer: PairedPeerId): Long {
        val displaced: PairedPeerId?
        val granted: Long
        synchronized(lock) {
            if (owner == peer) return epoch
            displaced = owner
            owner = peer
            granted = ++epoch
        }
        displaced?.let {
            tellStopped(it, granted - 1)
            notify(DeviceTransition(it, DeviceStanding.STANDBY, DeviceChangeReason.TAKEN_OVER, granted))
        }
        notify(DeviceTransition(peer, DeviceStanding.ACTIVE, DeviceChangeReason.SELECTED, granted))
        return granted
    }

    override fun release(peer: PairedPeerId): Boolean {
        val held: Long
        synchronized(lock) {
            if (owner != peer) return false
            held = epoch
            owner = null
            epoch++
        }
        tellStopped(peer, held)
        return true
    }

    private fun tellStopped(peer: PairedPeerId, held: Long) {
        stopped.forEach { runCatching { it(peer, held) } }
    }

    override fun connectionClosed(peer: PairedPeerId): Boolean = release(peer)

    override fun stand(peer: PairedPeerId): DeviceStand = synchronized(lock) {
        when (owner) {
            null -> DeviceStand.NoneActive
            peer -> DeviceStand.Active(epoch)
            else -> DeviceStand.Standby
        }
    }

    override fun isActive(peer: PairedPeerId, epoch: Long): Boolean = synchronized(lock) { owner == peer && this.epoch == epoch }

    private fun notify(transition: DeviceTransition) {
        runCatching { sink.deliver(transition) }
    }
}
