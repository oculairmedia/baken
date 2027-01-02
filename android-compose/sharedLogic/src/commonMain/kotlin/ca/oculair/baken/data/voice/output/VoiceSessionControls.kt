package ca.oculair.baken.data.voice.output

import ca.oculair.baken.data.voice.VoicePhase
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.engine.SpeechAudioMeter
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceMouth
import ca.oculair.baken.data.voice.loop.VoiceLoopState
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/**
 * Voice mode's live controls and what it is saying, for the voice card: the current reply's
 * [spokenProgress] (for a word-by-word highlight), the current [turn] (who speaks, since when),
 * microphone and speaker mute, and the speech speed. Every time is in milliseconds on [nowMs]'s
 * clock (monotonic, from when the controls were created).
 *
 * The two switches apply at once, also mid-reply, and are the person's alone: they survive a new
 * session and a restart (through [saveMicrophoneOff] and [saveReadAloudOff]), and nothing else sets
 * them. The microphone off means the ear hears nothing, so nothing is transcribed and nothing leaves
 * the device, while typing and reading aloud go on; read aloud off means no sentence is generated at
 * all, typed or spoken alike, so the reply is only shown as text. The speed is the stored setting; a
 * change applies from the next segment requested.
 */
class VoiceSessionControls internal constructor(
    timeSource: TimeSource,
    private val storedSpeed: StateFlow<SpeechSpeed>,
    private val saveSpeed: (SpeechSpeed) -> Unit,
    private val storedMicrophoneOff: Boolean = false,
    private val saveMicrophoneOff: (Boolean) -> Unit = {},
    private val storedReadAloudOff: Boolean = false,
    private val saveReadAloudOff: (Boolean) -> Unit = {},
) {
    private val origin = timeSource.markNow()
    private val tracker = SpokenProgressTracker(::nowMs) { storedSpeed.value }
    private val warmer = SpeechWarmer(timeSource)
    private val mutableTurn = MutableStateFlow<VoiceTurnClock?>(null)
    private val mutableMicrophoneMuted = MutableStateFlow(storedMicrophoneOff)
    internal val muteGeneration = MutableStateFlow(0L)
    private val mutableSpeakerMuted = MutableStateFlow(storedReadAloudOff)

    /** The segments of the current reply that have started playing, in order; empty between replies. */
    val spokenProgress: StateFlow<List<SpokenSegment>> = tracker.segments

    /**
     * The current turn: the person's from when they start speaking until the reply starts playing,
     * then the agent's until the person speaks again; null while voice mode waits for the person
     * (or is off).
     */
    val turn: StateFlow<VoiceTurnClock?> = mutableTurn.asStateFlow()

    /** Whether the microphone is muted. */
    val microphoneMuted: StateFlow<Boolean> = mutableMicrophoneMuted.asStateFlow()

    /** Whether the speaker is muted. */
    val speakerMuted: StateFlow<Boolean> = mutableSpeakerMuted.asStateFlow()

    /** The speed replies are spoken at. */
    val speechSpeed: StateFlow<SpeechSpeed> get() = storedSpeed

    /** Now, in milliseconds on the clock every time here uses. */
    fun nowMs(): Long = origin.elapsedNow().inWholeMilliseconds

    /** Mutes or unmutes the microphone. */
    fun setMicrophoneMuted(muted: Boolean) {
        if (muted) muteGeneration.value++
        mutableMicrophoneMuted.value = muted
        saveMicrophoneOff(muted)
    }

    /** Mutes or unmutes the speaker. */
    fun setSpeakerMuted(muted: Boolean) {
        mutableSpeakerMuted.value = muted
        saveReadAloudOff(muted)
    }

    /** Stores [speed] as the speed replies are spoken at. */
    fun setSpeechSpeed(speed: SpeechSpeed) = saveSpeed(speed)

    /** The meter a mouth reports each segment's audio length to. */
    internal val meter: SpeechAudioMeter get() = tracker

    /** The speed for the next request. */
    internal fun speed(): SpeechSpeed = storedSpeed.value

    /** [player], silenced while the speaker is muted. */
    internal fun speaker(player: AudioPlayer): AudioPlayer = LivePlayback(player, mutableSpeakerMuted)

    /**
     * The speaker for a live call: the host creates a call's sound itself, so with read aloud off the
     * call gets one that plays none of it (the words are shown instead) and never a device.
     */
    internal fun callSpeaker(): AudioPlayer = SilencedPlayer()

    /**
     * [ear] and [mouth] as the session's loop drives them: the ear hears nothing while the
     * microphone is off, sentences are not generated while read aloud is off, speech is followed,
     * and the spoken progress is cleared whenever the ear hears the person start a new turn.
     */
    internal fun engines(ear: VoiceEar, mouth: VoiceMouth): Pair<VoiceEar, VoiceMouth> =
        ListeningGate(ear, microphoneMuted, tracker::newReply) to SpokenSilence(tracker.track(mouth), speakerMuted)

    /** Warms the session's speech path with [block] when the person starts speaking. */
    internal fun warmUpWith(block: suspend () -> Unit) = warmer.attach(block)

    /**
     * Follows one session's loop [states] until cancelled: keeps [turn], starts a new reply when the
     * person starts speaking, and warms the speech path then.
     */
    internal suspend fun follow(states: Flow<VoiceLoopState>) = coroutineScope {
        var speaking = false
        states.collect { state ->
            if (state.userSpeaking && !speaking) {
                tracker.newReply()
                if (!speakerMuted.value) warmer.due()?.let { block -> launch { warmer.run(block) } }
            }
            speaking = state.userSpeaking
            mutableTurn.value = nextTurn(mutableTurn.value, state)
        }
    }

    /** The session ended: clears the progress and the turn. Both switches are the person's and stay as they were. */
    internal fun endSession() {
        warmer.detach()
        tracker.newReply()
        mutableTurn.value = null
    }

    private fun nextTurn(current: VoiceTurnClock?, state: VoiceLoopState): VoiceTurnClock? {
        val speaker = when {
            state.userSpeaking -> VoiceSpeaker.USER
            state.phase == VoicePhase.SPEAKING -> VoiceSpeaker.AGENT
            state.phase == VoicePhase.THINKING -> current?.speaker
            else -> null
        } ?: return null
        return if (current?.speaker == speaker) current else VoiceTurnClock(speaker, nowMs())
    }
}
