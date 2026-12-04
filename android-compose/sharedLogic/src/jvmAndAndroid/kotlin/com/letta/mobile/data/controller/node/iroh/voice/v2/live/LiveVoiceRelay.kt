package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.DeviceStand
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.host.v2.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.PairedPeerId
import com.letta.mobile.data.voice.live.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceEvent
import com.letta.mobile.data.voice.live.LiveVoiceSession
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch

/**
 * The host side of the live call: admits one call at a time for the active device, opens the duplex model behind the
 * Realtime-shaped [LiveVoiceSession], and ends the call the moment its device stops being active. It owns no audio and no
 * transport: the caller (the host's call lane) pumps frames through [LiveVoiceBridge].
 *
 * Arbitration:
 * - only the active device at its current epoch may open a call (`voice.standby` for another device,
 *   `voice.no_active_device` when none is active);
 * - one call at a time on the host (the duplex model serves one): a second open is `voice.busy`, and the first call is
 *   untouched;
 * - a device that is displaced, releases itself, or loses its connection has its call ended by the host
 *   ([LiveVoiceEvent.Ended]), and its later commands are refused.
 *
 * Nothing is persisted: no audio, no transcript, no call log.
 */
internal class LiveVoiceRelay(
    private val devices: ActiveVoiceDevices,
    private val connector: DuplexConnector,
    private val personas: DuplexPersonas,
    private val scope: CoroutineScope,
) {
    private val current = AtomicReference<RelayedCall?>(null)

    init {
        devices.onStopped { peer, epoch ->
            val call = current.get()
            if (call != null && call.peer == peer && call.epoch == epoch) scope.launch { call.endByHost() }
        }
    }

    /** Whether a call is active on this host right now. */
    val busy: Boolean get() = current.get() != null

    /**
     * Opens the call for [peer] (at [epoch]) with [agent]'s persona and returns its session. Throws [VoiceV2Refusal]: the
     * device codes above, `voice.busy`, or the duplex server's own (`voice.upstream_unreachable`).
     */
    suspend fun open(peer: PairedPeerId, epoch: Long, agent: AgentId?): LiveVoiceSession {
        when (devices.stand(peer)) {
            DeviceStand.NoneActive -> throw VoiceV2Refusal(HostVoiceV2ErrorCode.NO_ACTIVE_DEVICE)
            DeviceStand.Standby -> throw VoiceV2Refusal(HostVoiceV2ErrorCode.STANDBY)
            is DeviceStand.Active -> if (!devices.isActive(peer, epoch)) throw VoiceV2Refusal(HostVoiceV2ErrorCode.STANDBY)
        }
        val reserved = RelayedCall(peer, epoch)
        if (!current.compareAndSet(null, reserved)) throw VoiceV2Refusal(HostVoiceV2ErrorCode.BUSY)
        try {
            val link = connector.open(personas.personaFor(agent))
            val session = reserved.start(PersonaPlexLiveSession(link, scope))
            // Displaced while the model was being opened: the call ends before it begins.
            if (!devices.isActive(peer, epoch)) reserved.endByHost()
            return session
        } catch (failure: Throwable) {
            release(reserved)
            throw failure
        }
    }

    private fun release(call: RelayedCall) {
        current.compareAndSet(call, null)
    }

    /** One admitted call: its session behind a fence on the device, and the slot it holds until it ends. */
    private inner class RelayedCall(val peer: PairedPeerId, val epoch: Long) : LiveVoiceSession {
        private lateinit var inner: LiveVoiceSession

        fun start(session: LiveVoiceSession): LiveVoiceSession {
            inner = session
            return this
        }

        /** The slot is freed when the call itself ends, not when one collector stops listening. */
        override val events: Flow<LiveVoiceEvent> get() = inner.events.onCompletion { cause -> if (cause == null) release(this@RelayedCall) }

        override suspend fun send(command: LiveVoiceCommand) {
            if (!devices.isActive(peer, epoch)) throw VoiceV2Refusal(HostVoiceV2ErrorCode.STANDBY)
            inner.send(command)
        }

        override suspend fun close() {
            try {
                inner.close()
            } finally {
                release(this)
            }
        }

        /** The host ends the call because its device stopped being active. */
        suspend fun endByHost() {
            if (!::inner.isInitialized) return
            runCatching { inner.send(LiveVoiceCommand.End) }
        }
    }
}
