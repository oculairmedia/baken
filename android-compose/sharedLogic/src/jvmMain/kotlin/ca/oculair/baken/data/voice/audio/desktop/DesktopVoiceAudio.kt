package ca.oculair.baken.data.voice.audio.desktop

import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.local.nucleus.desktopLocalSpeechRecognizer
import ca.oculair.baken.data.voice.session.listening.ServerFirstRecognizer
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * Voice mode's audio on the desktop: the default Java Sound microphone and speaker ([DesktopAudio]).
 * Java Sound has no echo cancellation, so the microphone reports `echoCancelled = false` and voice
 * mode is half-duplex unless the person turns on interrupting by speaking (with headphones). The
 * device's own recogniser is [desktopLocalSpeechRecognizer] (Windows and macOS; none on Linux).
 */
object DesktopVoiceAudio : VoiceAudio {
    override fun microphone(format: AudioFrameFormat): AudioFrameSource = DesktopAudio.frameSource(format)

    override fun deviceChanges(): Flow<Unit> = DesktopAudio.deviceChanges()

    override fun speaker(): AudioPlayer = DesktopAudio.player()

    override fun speaker(owner: CoroutineScope): AudioPlayer = DesktopAudio.heldPlayer(owner)

    private val recognition by lazy { desktopRecognition(System.getProperty("os.name"), desktopLocalSpeechRecognizer) }

    override fun localRecognizer(): LocalSpeechRecognizer = recognition
}

internal fun desktopRecognition(os: String, local: LocalSpeechRecognizer): LocalSpeechRecognizer =
    if (os.startsWith("Windows")) ServerFirstRecognizer(local) else local
