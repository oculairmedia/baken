package ca.oculair.baken.ui.chat.voice

import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.endpoint.StreamingSpeechSynthesizer
import ca.oculair.baken.data.voice.plugin.SpeechPlugins
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import kotlinx.coroutines.CoroutineScope

/** Read preferences on demand: a remembered chat binding must see subsequent settings changes. */
internal class DeferredSpeechAudio(
    private val base: VoiceAudio,
    private val setup: VoiceSetupStore,
    create: () -> SpeechPlugins,
) : VoiceAudio by base {
    private val catalog by lazy(create)
    private val speaking by lazy { catalog.audio(base) }
    private val output get() = if (setup.speakingEngineId == null) base else speaking

    override val deviceSpeech get() = output.deviceSpeech
    override fun openSpeech(owner: CoroutineScope) = output.openSpeech(owner)
    override fun selectedSpeech(owner: CoroutineScope, server: StreamingSpeechSynthesizer) = output.selectedSpeech(owner, server)
    override fun localRecognizer() = base.localRecognizer()?.let {
        if (setup.listeningEngineId == null) it else catalog.listener(it)
    }
}
