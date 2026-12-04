package com.letta.mobile.data.voice.session.choice

import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.WakeWordEngineId
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.wake.WakeWordEngines
import com.letta.mobile.data.voice.wake.openwakeword.OpenWakeWordInferenceFactory
import okio.FileSystem
import okio.Path

/** What a platform gives wake-word detection: where its models live, the inference runtime, and whether a dev build may use non-commercial models. */
class WakeWordEnvironment(
    /** The filesystem the models are stored on. */
    val fileSystem: FileSystem,
    /** This app's own directory for wake models (it may be deleted wholesale). */
    val directory: Path,
    /** Runs the models on this platform. */
    val inference: OpenWakeWordInferenceFactory,
    /** Whether models the host marks dev-only (non-commercial) may be used: only in a dev build. */
    val allowDevOnly: Boolean,
)

/**
 * Everything a platform supplies to listen for wake phrases: the engines it can run, the exact
 * frame format they process, the phrases to arm (a fixed-set engine identifies each by its model
 * id) and which engine to try first.
 */
class WakeWordKit(
    /** The engines that can run here, with their assets. */
    val engines: WakeWordEngines,
    /** The frames the engines process; the microphone is opened in exactly this format. */
    val format: AudioFrameFormat,
    /** The phrases to arm. */
    val phrases: List<WakePhrase>,
    /** The engine to try first; null takes the first that can run. */
    val preferredEngine: WakeWordEngineId? = null,
)

/**
 * Where a wake-word kit comes from: a platform that can run a wake engine, over the models the host
 * assigned. Preparing may download models, so it is only called once the person opted in; null when
 * this device or host offers none (voice then continues with a tap).
 */
fun interface WakeWordProvider {
    /** The kit, or null when there is none. */
    suspend fun prepare(): WakeWordKit?
}
