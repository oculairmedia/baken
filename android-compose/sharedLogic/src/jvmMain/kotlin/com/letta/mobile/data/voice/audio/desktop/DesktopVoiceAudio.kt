package com.letta.mobile.data.voice.audio.desktop

import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.local.LocalSpeechRecognizer
import com.letta.mobile.data.voice.local.nucleus.desktopLocalSpeechRecognizer
import com.letta.mobile.data.voice.audio.port.VoiceAudio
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

    override fun localRecognizer(): LocalSpeechRecognizer = desktopLocalSpeechRecognizer
}
