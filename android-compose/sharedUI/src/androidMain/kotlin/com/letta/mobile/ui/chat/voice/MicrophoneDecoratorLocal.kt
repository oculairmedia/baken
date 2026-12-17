package com.letta.mobile.ui.chat.voice

import androidx.compose.runtime.staticCompositionLocalOf
import com.letta.mobile.data.voice.audio.android.MicrophoneDecorator

/**
 * The wrapper voice mode puts around the device microphone, provided by the app. Null (the default)
 * means the device microphone as is; only a debug build provides one.
 */
val LocalMicrophoneDecorator = staticCompositionLocalOf<MicrophoneDecorator?> { null }
