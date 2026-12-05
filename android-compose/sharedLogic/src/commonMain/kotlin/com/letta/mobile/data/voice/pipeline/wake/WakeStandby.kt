package com.letta.mobile.data.voice.pipeline.wake

import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.activation.VoiceActivationEvent
import com.letta.mobile.data.voice.activation.WakeWordActivationSource
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.host.client.turn.WakeModelRef
import com.letta.mobile.data.voice.session.choice.SharedEarMicrophone
import com.letta.mobile.data.voice.session.choice.WakeActivations
import com.letta.mobile.data.voice.session.choice.WakeWordKit
import com.letta.mobile.data.voice.wake.WakeWordEngines
import com.letta.mobile.data.voice.wake.WakeWordHit
import com.letta.mobile.data.voice.wake.WakeWordListener
import com.letta.mobile.data.voice.wake.WakeWordListenerConfig
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest

/**
 * Listens for the wake phrase while no voice session runs, and hands the microphone to a session
 * when one starts.
 *
 * - **Standby:** while [listening] is on and no session holds the microphone, the wake listener runs
 *   on [microphone]'s frames; each accepted hit is an [VoiceActivationEvent.Activated] on [activations]
 *   (through [WakeWordActivationSource]), and a degraded or ended listener is a
 *   [VoiceActivationEvent.Degraded] (voice carries on with a tap).
 * - **Handoff** ([MicrophoneHandoff]): when a session leaves rest, [release] stops the listener and
 *   suspends until it has let go. With a shared [microphone] the device is held open across the
 *   handoff and the ear reads it from the hit's [WakeWordHit.position] on ([earSource]), so the words
 *   said right after the phrase are not clipped; an ear that owns its capture (the device's own
 *   recogniser) is given a closed device instead, and the first words wait for its start. When the
 *   session returns to rest, [reclaim] resumes listening.
 *
 * The hit that started a session also names its agent: [wakeModel] is the hit's model id until the
 * session returns to rest, for the host to resolve.
 */
class WakeStandby(
    kit: WakeWordKit,
    private val microphone: SharedMicrophone,
) : SharedEarMicrophone, WakeActivations {
    /** The frames the microphone produces (the wake kit's format). */
    override val format: AudioFrameFormat = microphone.format

    private val hit = atomic<WakeWordHit?>(null)
    private val preRoll = atomic<SamplePosition?>(null)
    private val wanted = MutableStateFlow(false)
    private val claimed = MutableStateFlow(false)
    private val running = MutableStateFlow(false)
    private val heldForEar = atomic(false)
    private val sharing = atomic(false)
    private val listener = WakeWordListener(microphone.listenerSource, kit.engines, WakeWordListenerConfig(kit.preferredEngine))
    private val source = WakeWordActivationSource(listener, ::detected)

    init {
        listener.setPhrases(kit.phrases)
    }

    /** What the wake phrase asks of the loop, while listening is on. */
    @OptIn(ExperimentalCoroutinesApi::class)
    override val activations: Flow<VoiceActivationEvent> = combine(wanted, claimed) { on, taken -> on && !taken }
        .distinctUntilChanged()
        .transformLatest { active ->
            if (!active) return@transformLatest
            running.value = true
            try {
                emitAll(source.events)
            } finally {
                running.value = false
            }
        }

    /** Turns standby listening on or off (the person's opt-in); takes effect once no session holds the microphone. */
    override fun listening(on: Boolean) {
        wanted.value = on
    }

    /**
     * Whether the ear of the session being built reads this standby's microphone ([earSource], a
     * voice-activity ear: the device stays open across the handoff and the ear hears from the hit's
     * position on), or opens a capture of its own (the device's own recogniser: the device is released
     * completely first, and the words said before that ear starts are not heard). Set by the engine
     * factory for each session, before the loop activates.
     */
    override fun earShares(shares: Boolean) {
        sharing.value = shares
    }

    /** The microphone for the session's ear: from the wake hit's position on when a hit started it, else live. Reads the hit once. */
    override fun earSource(): AudioFrameSource = microphone.earSource { preRoll.getAndSet(null) }

    /** The model of the phrase that started the session, until it returns to rest. */
    fun wakeModel(): WakeModelRef? = hit.value?.phrase?.modelId?.let { WakeModelRef(it.value) }

    /** Lets the listener know the app is speaking (its own voice must not wake it). */
    fun appSpeaking(speaking: Boolean) = listener.setAppSpeaking(speaking)

    override suspend fun release() {
        // Held before the listener lets go, so the device never closes in between.
        if (sharing.value && heldForEar.compareAndSet(expect = false, update = true)) microphone.hold()
        claimed.value = true
        running.first { !it }
    }

    override fun reclaim() {
        if (!claimed.value) return
        hit.value = null
        preRoll.value = null
        if (heldForEar.compareAndSet(expect = true, update = false)) microphone.unhold()
        claimed.value = false
    }

    private fun detected(accepted: WakeWordHit) {
        hit.value = accepted
        preRoll.value = accepted.position
    }
}

/** An ear's microphone: [source] as is when the wake word is off, else the standby's shared one. */
fun earMicrophone(standby: WakeStandby?, source: () -> AudioFrameSource): AudioFrameSource =
    standby?.earSource() ?: source()
