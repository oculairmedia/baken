package ca.oculair.baken.data.voice.audio.port

import ca.oculair.baken.data.voice.speaker.SpeakerModelEnvironment
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.session.choice.WakeWordEnvironment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * The platform's microphone and speaker as voice mode uses them. Implementations only bind the
 * operating system's audio; every decision about when to open or release them is the controller's.
 */
interface VoiceAudio {
    /** Device synthesis support, independent of installed languages. */
    val deviceSpeech: Boolean get() = false

    /** Open one session's device synthesizer, if supported. */
    fun openSpeech(owner: CoroutineScope): DeviceSpeech? = null

    /** Only an explicit local selection can replace the route's synthesizer. */
    fun selectedSpeech(owner: CoroutineScope, server: ca.oculair.baken.data.voice.endpoint.StreamingSpeechSynthesizer): DeviceSpeech? = null

    /** A microphone frame source producing exactly [format]; nothing is opened until it is collected. */
    fun microphone(format: AudioFrameFormat): AudioFrameSource

    /** Emits when audio devices are added or removed, so a lost microphone is reopened promptly. */
    fun deviceChanges(): Flow<Unit>

    /** The speaker. It plays 16-bit PCM as it streams in. */
    fun speaker(): AudioPlayer

    /**
     * The speaker for one session whose [owner] scope bounds what it may keep between streams: a
     * platform may keep its output open across a reply's sentences and must release it by the time
     * [owner] ends. The plain [speaker] by default.
     */
    fun speaker(owner: CoroutineScope): AudioPlayer = speaker()

    /**
     * The device's own speech recogniser, or null where the platform supplies none (voice mode then
     * listens through the speech server). Creating it opens nothing.
     */
    fun localRecognizer(): LocalSpeechRecognizer? = null

    /**
     * Where wake-word models are stored and run on this platform, or null where it cannot run the wake
     * phrase (voice mode then starts only with a press).
     */
    fun wakeWords(): WakeWordEnvironment? = null

    /** Platform support for caching and running the speaker verification model. */
    fun speakerModel(): SpeakerModelEnvironment? = null
}

/**
 * Whether this platform's voice-mode microphone path is echo-cancelled
 * ([AudioFrameSource.echoCancelled]); creating the source opens nothing, so this is safe to read
 * before any session (the Voice settings use it).
 */
val VoiceAudio.echoCancelled: Boolean get() = microphone(AudioFrameFormat()).echoCancelled

/** Device speech resources owned by one voice session. */
interface DeviceSpeech : ca.oculair.baken.data.voice.endpoint.StreamingSpeechSynthesizer, AutoCloseable

internal sealed class SpeechFailure : Exception(), ca.oculair.baken.data.voice.CodedSpeechFailure {
    override val code: ca.oculair.baken.data.voice.VoiceErrorCode
        get() = when (this) {
            is LanguageMissing -> ca.oculair.baken.data.voice.VoiceErrorCode.DEVICE_LANGUAGE
            is EngineMissing -> ca.oculair.baken.data.voice.VoiceErrorCode.DEVICE_ENGINE
            is SynthesisFailed, is TimedOut -> ca.oculair.baken.data.voice.VoiceErrorCode.DEVICE_SPEAKING
        }

    class EngineMissing : SpeechFailure()
    class LanguageMissing : SpeechFailure()
    class SynthesisFailed : SpeechFailure()
    class TimedOut : SpeechFailure()
}
