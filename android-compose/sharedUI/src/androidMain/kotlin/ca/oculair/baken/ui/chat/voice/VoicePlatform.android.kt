package ca.oculair.baken.ui.chat.voice

import ca.oculair.baken.data.voice.audio.opus.OpusCodec
import ca.oculair.baken.data.voice.audio.opus.LiveOpusCodec

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.voice_engine_fallback
import ca.oculair.baken.data.voice.audio.android.AndroidVoiceAudio
import ca.oculair.baken.data.voice.endpoint.SpeechHttpEngines
import ca.oculair.baken.data.voice.session.MicrophoneAccess
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val voiceModeSupported: Boolean = true

internal actual val speechEndpointIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun newSpeechHttpEngine(target: String?): HttpClientEngine = SpeechHttpEngines.create(target)

/** `AudioRecord` and `AudioTrack` over the application context. */
@Composable
internal actual fun rememberVoiceAudio(): VoiceAudio? {
    val context = LocalContext.current
    // A debuggable build is a dev build: the host's non-commercial wake models are offered there only.
    val dev = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    val decorator = LocalMicrophoneDecorator.current
    val store = LocalVoiceSetup.current?.store
    val fallback = org.jetbrains.compose.resources.stringResource(Res.string.voice_engine_fallback)
    return remember(context, decorator, store, fallback) {
        AndroidVoiceAudio(context, devBuild = dev, microphoneDecorator = decorator).apply {
            if (store != null) bind(store) {
                android.widget.Toast.makeText(context, fallback, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
}

/** `RECORD_AUDIO`, read from the context and asked for through the Activity Result API. */
@Composable
internal actual fun rememberMicrophoneAccess(): MicrophoneAccess {
    val context = LocalContext.current
    val access = remember(context) { AndroidMicrophoneAccess(context) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), access::answer)
    SideEffect { access.launcher = launcher }
    return access
}

/** Asks for `RECORD_AUDIO` once per request; a launch that cannot run counts as a refusal. */
private class AndroidMicrophoneAccess(private val context: Context) : MicrophoneAccess {
    var launcher: ActivityResultLauncher<String>? = null
    private var pending: ((Boolean) -> Unit)? = null

    override fun granted(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun request(onResult: (Boolean) -> Unit) {
        val launch = launcher ?: return onResult(false)
        pending = onResult
        val started = runCatching { launch.launch(Manifest.permission.RECORD_AUDIO) }.isSuccess
        if (!started) answer(false)
    }

    fun answer(granted: Boolean) {
        val callback = pending ?: return
        pending = null
        callback(granted)
    }
}

internal actual val liveVoiceCodec: OpusCodec? = LiveOpusCodec

@Composable
internal actual fun voiceInstaller(): (() -> Unit)? {
    val context = LocalContext.current
    return {
        val intent = android.content.Intent(android.speech.tts.TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
        try {
            context.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            context.startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
        }
    }
}

@Composable
internal actual fun phoneNetwork(): Boolean? {
    val context = LocalContext.current.applicationContext
    val online = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.runtime.DisposableEffect(context) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var engine: android.speech.tts.TextToSpeech? = null
        engine = android.speech.tts.TextToSpeech(context) { result ->
            main.post {
                if (result == android.speech.tts.TextToSpeech.SUCCESS) online.value = engine?.needsNetwork() == true
            }
        }
        onDispose {
            engine?.shutdown()
            engine = null
        }
    }
    return online.value
}

private fun android.speech.tts.TextToSpeech.needsNetwork(): Boolean {
    val locale = java.util.Locale.getDefault()
    if (setLanguage(locale) < 0) return false
    val offline = voices.orEmpty().any { it.locale.language == locale.language && !it.isNetworkConnectionRequired }
    return !offline && voice?.isNetworkConnectionRequired == true
}
