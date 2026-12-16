package com.letta.mobile.ui.chat.voice

import com.letta.mobile.data.voice.audio.opus.OpusCodec
import com.letta.mobile.data.voice.audio.opus.AndroidOpusCodec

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
import com.letta.mobile.data.voice.audio.android.AndroidVoiceAudio
import com.letta.mobile.data.voice.endpoint.SpeechHttpEngines
import com.letta.mobile.data.voice.session.MicrophoneAccess
import com.letta.mobile.data.voice.audio.port.VoiceAudio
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
    return remember(context, decorator) { AndroidVoiceAudio(context, devBuild = dev, microphoneDecorator = decorator) }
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

internal actual val liveVoiceCodec: OpusCodec?
    get() = AndroidOpusCodec.takeIf { android.os.Build.VERSION.SDK_INT >= 29 }
