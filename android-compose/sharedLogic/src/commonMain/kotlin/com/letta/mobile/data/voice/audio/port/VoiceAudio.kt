package com.letta.mobile.data.voice.audio.port

import com.letta.mobile.data.voice.speaker.SpeakerModelEnvironment
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.local.LocalSpeechRecognizer
import com.letta.mobile.data.voice.session.choice.WakeWordEnvironment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * The platform's microphone and speaker as voice mode uses them. Implementations only bind the
 * operating system's audio; every decision about when to open or release them is the controller's.
 */
interface VoiceAudio {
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
