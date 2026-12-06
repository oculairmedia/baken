package com.letta.mobile.data.voice.pipeline.wake

import com.letta.mobile.data.voice.activation.VoiceActivationEvent
import com.letta.mobile.data.voice.audio.port.VoiceAudio
import com.letta.mobile.data.voice.session.choice.WakeActivations
import com.letta.mobile.data.voice.session.choice.WakeWordProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

/**
 * The wake phrase for one page's voice mode, built lazily and only once the person opted in: nothing
 * is prepared (no model downloaded, no microphone opened) until [listening] is turned on. The
 * [provider] supplies the engines and phrases ([WakeWordProvider.prepare], which may download the
 * host's models); the first successful kit builds one [WakeStandby] over a [SharedMicrophone] on the
 * platform's microphone in exactly the kit's frame format, and later changes only switch it on or off.
 * A provider with no kit leaves the wake phrase silently unavailable: voice carries on with a tap.
 *
 * Used as the voice controller's [WakeActivations]; [standby] is what the engine factory reads to hand
 * the session's ear the shared microphone and the hit's model.
 */
class WakeStandbyHolder(
    private val provider: WakeWordProvider?,
    private val audio: VoiceAudio,
    private val scope: CoroutineScope,
) : WakeActivations {
    private val built = MutableStateFlow<WakeStandby?>(null)
    private val wanted = MutableStateFlow(false)

    /** The standby once it has been built; null before the person opted in or where there is none. */
    fun standby(): WakeStandby? = built.value

    @OptIn(ExperimentalCoroutinesApi::class)
    override val activations: Flow<VoiceActivationEvent> = built.flatMapLatest { it?.activations ?: emptyFlow() }

    override fun listening(on: Boolean) {
        wanted.value = on
        val existing = built.value
        when {
            existing != null -> existing.listening(on)
            on -> scope.launch { prepare() }
        }
    }

    override fun reclaim() {
        built.value?.reclaim()
    }

    private suspend fun prepare() {
        val kit = provider?.prepare() ?: return
        if (!wanted.value || built.value != null) return
        val microphone = SharedMicrophone(audio.microphone(kit.format), scope)
        val standby = WakeStandby(kit, microphone)
        standby.listening(true)
        built.value = standby
    }
}
