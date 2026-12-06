package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.audio.opus.OpusCodec
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.ClientEndReason
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveSession
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch

/**
 * The host side of the live call: admits one call at a time for the active device, opens the duplex model behind the
 * Realtime-shaped [LiveSession], and ends the call the moment its device stops being active. It owns no transport: the caller
 * (the host's call lane) pumps frames through [LiveVoiceBridge].
 *
 * Arbitration:
 * - only the active device at its current epoch may open a call (`voice.v2.standby` otherwise);
 * - one call at a time on the host (the duplex model serves one): a second open is `voice.busy` and the first call is untouched;
 * - a device that is displaced, releases itself, or loses its connection past its grace has its call ended by the host
 *   (`voice.ended`), and its later events are refused.
 *
 * Nothing is persisted: no audio, no transcript, no call log.
 */
internal class LiveVoiceRelay(
    private val devices: ActiveVoiceDevices,
    private val connector: DuplexConnector,
    private val personas: DuplexPersonas,
    private val codec: OpusCodec,
    private val scope: CoroutineScope,
    private val newCallId: () -> VoiceCallId = { VoiceCallId("call-${UUID.randomUUID()}") },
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

    /** The call [peer] has open, if any. */
    fun callOf(peer: String): LiveSession? = current.get()?.takeIf { it.peer == peer }

    /**
     * Opens the call for [peer] (at [epoch]) with [agent]'s persona and returns its session. Throws [VoiceV2Refusal]:
     * `voice.v2.standby`, `voice.busy`, or the duplex server's own (`voice.upstream_unreachable`).
     */
    suspend fun open(peer: String, epoch: Long, agent: AgentId?): LiveSession {
        if (!devices.isActive(peer, epoch)) throw VoiceV2Refusal(HostVoiceV2ErrorCode.STANDBY)
        val reserved = RelayedCall(peer, epoch, newCallId())
        if (!current.compareAndSet(null, reserved)) throw VoiceV2Refusal(HostVoiceErrorCode.BUSY)
        var opened = false
        try {
            val link = connector.open(personas.personaFor(agent))
            reserved.start(PersonaPlexLiveSession(reserved.callId, link, codec, scope))
            opened = true
        } finally {
            if (!opened) release(reserved)
        }
        // Displaced while the model was being opened: the call ends before it begins.
        if (!devices.isActive(peer, epoch)) reserved.endByHost()
        return reserved
    }

    private fun release(call: RelayedCall) {
        current.compareAndSet(call, null)
    }

    /** One admitted call: its session behind a fence on the device, and the slot it holds until it ends. */
    private inner class RelayedCall(val peer: String, val epoch: Long, override val callId: VoiceCallId) : LiveSession {
        private lateinit var inner: PersonaPlexLiveSession

        fun start(session: PersonaPlexLiveSession) {
            inner = session
        }

        /** The slot is freed when the call itself ends, not when one collector stops listening. */
        override val events: Flow<LiveEvent>
            get() = inner.events.onCompletion { cause -> if (cause == null) release(this@RelayedCall) }

        override suspend fun send(event: LiveEvent) {
            if (!devices.isActive(peer, epoch)) throw VoiceV2Refusal(HostVoiceV2ErrorCode.STANDBY)
            inner.send(event)
        }

        override suspend fun end(reason: ClientEndReason) {
            try {
                inner.end(reason)
            } finally {
                release(this)
            }
        }

        /** The host ends the call because its device stopped being active. */
        suspend fun endByHost() {
            if (!::inner.isInitialized) return
            runCatching { inner.end(ClientEndReason.APP_STOPPED) }
            release(this)
        }
    }
}
