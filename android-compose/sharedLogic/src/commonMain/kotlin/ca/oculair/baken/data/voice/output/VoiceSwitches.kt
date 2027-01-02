package ca.oculair.baken.data.voice.output

/**
 * Whether a wake hit may start voice mode: the microphone is off pauses the wake phrase, so a hit
 * that arrives anyway starts nothing (the listener is stopped as well; this covers the moment in
 * between).
 */
internal fun isWokenSilently(microphoneMuted: Boolean): Boolean = microphoneMuted

/**
 * The person's two voice switches as stored: whether the microphone is off (its capture and speech
 * recognition stop) and whether replies are read aloud. They are the person's alone: nothing else
 * sets them, and they outlive a session and a restart. They are kept with the rest of the voice
 * setup ([ca.oculair.baken.data.voice.session.VoiceSetupStore.switches]) and written through its own
 * [saveMicrophoneOff] and [saveReadAloud].
 */
class VoiceSwitches internal constructor(
    /** Whether the microphone is off. */
    val microphoneOff: Boolean,
    /** Whether replies are read aloud. */
    val readAloud: Boolean,
    /** Stores whether the microphone is off; takes effect at once, in a running session too. */
    private val saveMicrophoneOff: (Boolean) -> Unit,
    /** Stores whether replies are read aloud; takes effect at once, in a running session too. */
    private val saveReadAloud: (Boolean) -> Unit,
) {
    /** Records that the microphone is off (or on). */
    fun microphoneTurned(off: Boolean) = saveMicrophoneOff(off)

    /** Records that replies are read aloud (or not). */
    fun readAloudTurned(on: Boolean) = saveReadAloud(on)

    /** The stored keys. */
    companion object {
        /** Whether the microphone is off (capture and speech recognition stopped). */
        internal const val KEY_MICROPHONE_OFF: String = "voice.microphoneOff"

        /** Whether replies are not read aloud (no sentence is generated). */
        internal const val KEY_READ_ALOUD_OFF: String = "voice.readAloudOff"
    }
}
