package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import kotlinx.coroutines.CoroutineScope

/** Supply to the existing device route. Factories must probe native support before returning. */
internal class PluginAudio(
    private val original: VoiceAudio,
    private val registry: SpeechRegistry,
    private val listener: (SpeechManifest) -> LocalSpeechRecognizer,
    private val speakerFactory: (SpeechManifest, CoroutineScope) -> DeviceSpeech,
) : VoiceAudio by original {
    override val deviceSpeech: Boolean
        get() = original.deviceSpeech || registry.chosen(Role.speaking) != null

    override fun localRecognizer(): LocalSpeechRecognizer? =
        registry.resolve(Role.listening, original::localRecognizer, listener)

    override fun openSpeech(owner: CoroutineScope): DeviceSpeech? =
        registry.resolve(Role.speaking, { original.openSpeech(owner) }) { speakerFactory(it, owner) }
}
