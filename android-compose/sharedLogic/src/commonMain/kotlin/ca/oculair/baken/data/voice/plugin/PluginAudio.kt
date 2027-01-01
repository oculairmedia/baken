package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Role
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest

import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import kotlinx.coroutines.CoroutineScope

/** Session snapshot. No disk or native setup on the synchronous audio getters. */
internal class PluginAudio private constructor(
    private val original: VoiceAudio,
    private val listener: LocalSpeechRecognizer?,
    private val speech: DeviceSpeech?,
) : VoiceAudio by original {
    override val deviceSpeech: Boolean get() = speech != null || original.deviceSpeech
    override fun localRecognizer() = listener ?: original.localRecognizer()
    override fun openSpeech(owner: CoroutineScope) = speech ?: original.openSpeech(owner)

    companion object {
        /** Prepare once per session. The session owns and closes its device speech. */
        suspend fun prepare(
            original: VoiceAudio,
            registry: SpeechRegistry,
            listener: (SpeechManifest) -> LocalSpeechRecognizer,
            speaker: (SpeechManifest) -> DeviceSpeech,
        ) = PluginAudio(
            original,
            registry.resolve(Role.LISTENING, { null }, listener),
            registry.resolve(Role.SPEAKING, { null }, speaker),
        )
    }
}
