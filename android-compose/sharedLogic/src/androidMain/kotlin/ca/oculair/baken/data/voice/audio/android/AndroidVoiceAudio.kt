package ca.oculair.baken.data.voice.audio.android

import android.content.Context
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.android.clientstore.speakerModelCache
import ca.oculair.baken.data.voice.audio.android.clientstore.wakeModelCache
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.local.nucleus.androidLocalSpeechRecognizer
import ca.oculair.baken.data.voice.session.choice.WakeWordEnvironment
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.speaker.AndroidSpeakerModels
import ca.oculair.baken.data.voice.speaker.SpeakerModelEnvironment
import ca.oculair.baken.data.voice.wake.openwakeword.AndroidOpenWakeWordInferenceFactory
import okio.FileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * Voice mode's audio on Android ([AndroidAudio]): `AudioRecord` on the communication path, so echo
 * cancellation lets the person talk over the reply (the microphone reports `echoCancelled` when the
 * device offers the canceller), and `AudioTrack` with assistant usage. Capture
 * fails with PERMISSION_REQUIRED until `RECORD_AUDIO` is granted. The device's own recogniser is
 * [androidLocalSpeechRecognizer].
 */
class AndroidVoiceAudio(
    context: Context,
    private val devBuild: Boolean = false,
    /** Optional wrapper around each microphone this creates; null (the default) hands out the device microphone as is. */
    private val microphoneDecorator: MicrophoneDecorator? = null,
) : VoiceAudio {
    private val appContext = context.applicationContext
    private val audio = AndroidAudio(appContext)
    private val models = wakeModelCache(context)
    private val speakerModels = speakerModelCache(context)
    private val recognizer = androidLocalSpeechRecognizer(context)

    override fun microphone(format: AudioFrameFormat): AudioFrameSource {
        val device = audio.frameSource(format, AndroidCaptureOptions(mode = AndroidCaptureMode.COMMUNICATION))
        return microphoneDecorator?.wrap(appContext, device) ?: device
    }

    override fun deviceChanges(): Flow<Unit> = audio.deviceChanges()

    override fun speaker(): AudioPlayer = audio.player()

    override fun speaker(owner: CoroutineScope): AudioPlayer = audio.heldPlayer(owner)

    override val deviceSpeech: Boolean get() = true
    override fun openSpeech(owner: CoroutineScope): DeviceSpeech = AndroidDeviceSpeech(appContext, owner)

    private var select: (LocalSpeechRecognizer) -> LocalSpeechRecognizer = { it }

    /** Resolve a local listener when a session is built. */
    fun bind(listener: (LocalSpeechRecognizer) -> LocalSpeechRecognizer) { select = listener }

    override fun localRecognizer(): LocalSpeechRecognizer = select(recognizer)

    /** Cached wake models run by ONNX Runtime; non-commercial models only in dev builds. */
    override fun wakeWords(): WakeWordEnvironment =
        WakeWordEnvironment(FileSystem.SYSTEM, models, AndroidOpenWakeWordInferenceFactory, allowDevOnly = devBuild)

    /** The speaker model in a cache outside backup ([speakerModelCache]), run by ONNX Runtime. */
    override fun speakerModel(): SpeakerModelEnvironment =
        SpeakerModelEnvironment(FileSystem.SYSTEM, speakerModels, AndroidSpeakerModels)
}
