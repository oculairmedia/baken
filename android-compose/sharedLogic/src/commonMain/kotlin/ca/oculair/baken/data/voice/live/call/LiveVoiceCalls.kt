package ca.oculair.baken.data.voice.live.call

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceTurnRef
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.host.client.DeviceIntent
import ca.oculair.baken.data.voice.host.client.DeviceOwnership
import ca.oculair.baken.data.voice.host.client.VoiceRoute
import ca.oculair.baken.data.voice.live.LiveVoiceDriver
import ca.oculair.baken.data.voice.responder.VoiceConversationKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What the person was in the middle of when voice mode escalates to a live call: the words that
 * triggered it, if any. The call factory decides how the host gets it (the session's `session.update`
 * or an opening turn). Its [toString] carries no words.
 */
class LiveVoiceSeed(
    /** The utterance that led to the escalation, or null when the person simply started a call. Never log it. */
    val utterance: VoiceText? = null,
    /** The host turn whose transcript is already in the conversation. */
    val turn: VoiceTurnRef? = null,
    /** Whether the host requested that turn's audio as a seed. */
    val wantsSeedAudio: Boolean = false,
) {
    override fun toString(): String = "LiveVoiceSeed(utterance=${utterance != null})"
}

/** What a [LiveVoiceCalls] factory builds one call from. Its [toString] carries no words or addresses. */
class LiveVoiceCallRequest(
    /** What carries over from the turn-based session. */
    val seed: LiveVoiceSeed,
    /** The host route the call travels; live calls exist only through a host. */
    val route: VoiceRoute.Host,
    /** The conversation the call belongs to, if the chat session knows it yet. */
    val conversation: VoiceConversationKey?,
    /** The agent answering the call, if the chat session captured one. */
    val agentId: String?,
    /** Whether the microphone is muted; hand it to [LiveVoiceDriver] so muting stays one switch. */
    val microphoneMuted: StateFlow<Boolean>,
    /** Wraps the call's speaker so the speaker mute applies; use it on the [AudioPlayer] given to the driver. */
    val speaker: (AudioPlayer) -> AudioPlayer,
    /**
     * Whether read aloud is off. The host creates a call's sound, so a call cannot refuse to generate
     * it; with read aloud off the driver is given [speaker] already silent, so none of it is played
     * (the host's accounting still counts it) and the words are shown instead.
     */
    val readAloudOff: StateFlow<Boolean> = MutableStateFlow(false),
    /**
     * The call's standing with the host's voice device: what it may do when the host answers that another device is active (an
     * explicit start takes it over, a call the host's triage escalated to claims it only when it is free), and whether the host
     * has accepted it as the holder yet.
     */
    val ownership: DeviceOwnership = DeviceOwnership.forCall(DeviceIntent.CLAIM),
) {
    /** What the call may do about the device; spent when the call starts. */
    val deviceIntent: DeviceIntent get() = ownership.intent

    override fun toString(): String = "LiveVoiceCallRequest(seed=$seed)"
}

/**
 * Builds live calls for voice-mode escalation. The engine factory exposes this optional capability.
 * Creating a call opens nothing; the driver does that when it runs.
 */
fun interface LiveVoiceCalls {
    /** A driver for the call, or null when this device or host cannot hold one now. */
    fun create(request: LiveVoiceCallRequest): LiveVoiceDriver?
}

/**
 * One running call as the controller holds it: its [driver], the [job] of the scope it runs in, and
 * whether the turn-based loop [resumeLoop] comes back when it ends. [watchers] are the coroutines in
 * that scope that follow the driver's state.
 */
internal class LiveVoiceCallHandle(
    /** The driver running the call. */
    val driver: LiveVoiceDriver,
    /** The job of the call's scope; cancelling it releases everything the call started. */
    val job: kotlinx.coroutines.Job,
    /** Whether the loop that was running before the call comes back when it ends. */
    val resumeLoop: Boolean,
) {
    /** The coroutines that follow [driver]'s state; cancelled with the call. */
    val watchers: MutableList<kotlinx.coroutines.Job> = mutableListOf()

}
