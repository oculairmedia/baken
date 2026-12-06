package com.letta.mobile.data.voice.live.call

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.device.FrameAudioCapture
import com.letta.mobile.data.voice.audio.opus.OpusCodec
import com.letta.mobile.data.voice.audio.pcm.VoiceAudioException
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.client.HostVoiceLink
import com.letta.mobile.data.voice.host.client.LiveVoiceStream
import com.letta.mobile.data.voice.host.v2.DeviceSelectRequest
import com.letta.mobile.data.voice.host.v2.live.LiveAudioFormat
import com.letta.mobile.data.voice.host.v2.live.LiveTransport
import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.base.EndProposalId
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.LiveClientEvents
import com.letta.mobile.data.voice.host.v2.live.LiveEndRequest
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveItemId
import com.letta.mobile.data.voice.host.v2.live.LiveStartRequest
import com.letta.mobile.data.voice.host.v2.live.LiveStartResult
import com.letta.mobile.data.voice.host.v2.turn.TurnFocus
import com.letta.mobile.data.voice.host.v2.turn.TurnTarget
import com.letta.mobile.data.voice.live.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceDriver
import com.letta.mobile.data.voice.live.LiveVoiceEvent
import com.letta.mobile.data.voice.live.LiveVoiceItemId
import com.letta.mobile.data.voice.live.LiveVoiceSession
import com.letta.mobile.data.voice.session.VoiceAudio
import com.letta.mobile.data.voice.speaker.BargeInGate
import com.letta.mobile.data.voice.speaker.LiveSpeakerCheck
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.seconds

/**
 * Creates calls only on an advertised voice v2 host. Audio is opened by the driver. [bargeInGate] is asked
 * for each call: with an enrolled voice, the host's speech-started interrupts a playing reply only when
 * the gate admits the speaker (otherwise the client keeps playing and declines the barge-in).
 */
class HostLiveVoiceCalls(
    private val link: HostVoiceLink,
    private val audio: VoiceAudio,
    private val codec: OpusCodec,
    private val bargeInGate: () -> BargeInGate? = { null },
) : LiveVoiceCalls {
    /** Whether the current host advertises the live protocol. */
    val available: Boolean get() = HostVoiceV2Wire.CAPABILITY in link.hostCapabilities

    override fun create(request: LiveVoiceCallRequest): LiveVoiceDriver? {
        if (!available) return null
        val agent = request.agentId?.let(::AgentId)
        val focus = agent?.let { id -> request.conversation?.let { TurnFocus(id, ConversationId(it.value)) } }
        val host = HostLiveVoiceSession(link, LiveStartRequest(target = TurnTarget(agentId = agent, focus = focus)))
        val capture = FrameAudioCapture(audio::microphone)
        val speaker = request.speaker(audio.speaker())
        val gate = bargeInGate() ?: return LiveVoiceDriver(host, capture, speaker, codec, microphoneMuted = request.microphoneMuted)
        val check = LiveSpeakerCheck(gate, HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ, BARGE_IN_WINDOW, BARGE_IN_WAIT)
        val player = PlayingTracker(speaker)
        val session = VerifiedLiveSession(host, check, { player.playing }, host::declineBargeIn)
        return LiveVoiceDriver(session, CheckedCapture(capture, check), player, codec, microphoneMuted = request.microphoneMuted)
    }

    private companion object {
        /** One second of the call's microphone, pre-roll included, is judged. */
        const val BARGE_IN_WINDOW = HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ

        /** Judged 640 ms after the host's speech-started, or when the speech stops first. */
        const val BARGE_IN_WAIT = HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ * 640 / 1_000
    }
}

internal class HostLiveVoiceSession(private val link: HostVoiceLink, private val request: LiveStartRequest) : LiveVoiceSession {
    private var callId: VoiceCallId? = null
    private var stream: LiveVoiceStream? = null
    private var proposal: EndProposalId? = null

    override val events = flow {
        val connection = withTimeoutOrNull(10.seconds) { open() } ?: throw VoiceAudioException(VoiceErrorCode.UNREACHABLE)
        connection.frames.collect { frame ->
            val wire = json.decodeFromString<LiveEvent>(frame)
            if (wire.type == LiveEventType.END_PROPOSED) proposal = wire.proposalId
            if (wire.type == LiveEventType.SESSION_CREATED) {
                connection.send(json.encodeToString(LiveEvent(LiveEventType.SESSION_UPDATE)))
            }
            wire.toDriverEvent()?.let { emit(it) }
        }
    }

    private suspend fun start(): LiveStartResult {
        val params = json.encodeToJsonElement(request).jsonObject
        var result = link.call(HostVoiceV2Wire.LIVE_START, params)
        if (result.error == HostVoiceV2ErrorCode.STANDBY.wire) {
            val selection = json.encodeToJsonElement(DeviceSelectRequest(takeover = false)).jsonObject
            if (link.call(HostVoiceV2Wire.DEVICE_SELECT, selection).success) {
                result = link.call(HostVoiceV2Wire.LIVE_START, params)
            }
        }
        if (!result.success) throw VoiceAudioException(liveError(result.error))
        return json.decodeFromString<LiveStartResult>(checkNotNull(result.result).toString())
    }

    private suspend fun open(): LiveVoiceStream {
        val started = start()
        callId = started.callId
        val transport = started.transport
        if (!transport.isSupportedLiveTransport()) throw VoiceAudioException(VoiceErrorCode.UNSUPPORTED_FORMAT)
        return checkNotNull(link.openLiveStream(transport.alpn)).also { stream = it }
    }

    override suspend fun send(command: LiveVoiceCommand) {
        val wire = command.toWire(proposal) ?: return
        stream?.send(json.encodeToString(wire))
    }

    private fun LiveVoiceCommand.toWire(proposal: EndProposalId?): LiveEvent? = when (this) {
            // The driver queues its update before ready; the wire handshake sends it after session.created.
            LiveVoiceCommand.SessionUpdate, is LiveVoiceCommand.Playback -> null
            is LiveVoiceCommand.AppendAudio -> LiveClientEvents.append(Base64.encode(audio))
            is LiveVoiceCommand.Truncate -> LiveClientEvents.truncate(LiveItemId(itemId.value), CallSample(position.value))
            LiveVoiceCommand.CancelResponse -> LiveClientEvents.cancelResponse()
            LiveVoiceCommand.CancelAutoEnd -> cancelEnd(proposal)
            LiveVoiceCommand.CommitAudio, LiveVoiceCommand.ClearAudio, LiveVoiceCommand.End -> fixedClientEvents.getValue(this)
    }

    private fun cancelEnd(proposal: EndProposalId?): LiveEvent? = proposal?.let(LiveClientEvents::cancelEnd)

    /** `voice.barge_in.declined`: the speech the host reported over reply [item] was not the enrolled person. */
    suspend fun declineBargeIn(item: LiveVoiceItemId?) {
        stream?.send(json.encodeToString(LiveClientEvents.declineBargeIn(item?.let { LiveItemId(it.value) })))
    }

    override suspend fun close() {
        try {
            stream?.close()
        } finally {
            stream = null
            val id = callId
            callId = null
            if (id != null) link.call(HostVoiceV2Wire.LIVE_END, json.encodeToJsonElement(LiveEndRequest(id)).jsonObject)
        }
    }
}

private val json = LettaJson.wire

/** The client events that carry nothing but their type (and, for the end, the reason). */
private val fixedClientEvents: Map<LiveVoiceCommand, LiveEvent> = mapOf(
    LiveVoiceCommand.CommitAudio to LiveEvent(LiveEventType.AUDIO_COMMIT),
    LiveVoiceCommand.ClearAudio to LiveEvent(LiveEventType.AUDIO_CLEAR),
    LiveVoiceCommand.End to LiveEvent(LiveEventType.END, reason = "user"),
)

/**
 * The voice loop's code for a failed live response's `error`: the host's v2 codes first, then v1's
 * (and the transport's). An unknown code is the host's own failure, so it is never reported as the
 * speech server's refusal.
 */
private fun liveError(code: String?): VoiceErrorCode = when (code) {
    "forbidden", "voice.consent_required" -> VoiceErrorCode.PERMISSION_REQUIRED
    "voice.v2.standby" -> VoiceErrorCode.BUSY
    "voice.busy" -> VoiceErrorCode.BUSY
    else -> HostVoiceV2ErrorCode.fromWire(code)?.voiceCode ?: HostVoiceErrorCode.fromWire(code).voiceCode
}

private fun LiveEvent.toDriverEvent(): LiveVoiceEvent? {
    return when (type) {
        LiveEventType.SESSION_CREATED -> LiveVoiceEvent.Ready
        LiveEventType.RESPONSE_DONE -> LiveVoiceEvent.ResponseDone
        LiveEventType.END_PROPOSED -> LiveVoiceEvent.AutoEndProposed
        LiveEventType.ENDED -> LiveVoiceEvent.Ended
        LiveEventType.ERROR -> LiveVoiceEvent.Error(liveError(error?.code))
        else -> toSpeechEvent() ?: toOutputEvent()
    }
}

private fun LiveEvent.toSpeechEvent(): LiveVoiceEvent? = when (type) {
    LiveEventType.SPEECH_STARTED -> LiveVoiceEvent.SpeechStarted
    LiveEventType.SPEECH_STOPPED -> LiveVoiceEvent.SpeechStopped
    else -> null
}

private fun LiveEvent.toOutputEvent(): LiveVoiceEvent? {
    val item = itemId?.let(::LiveVoiceItemId) ?: return null
    return when (type) {
        LiveEventType.RESPONSE_AUDIO_DELTA -> delta?.let { LiveVoiceEvent.AudioDelta(item, Base64.decode(it)) }
        LiveEventType.RESPONSE_AUDIO_DONE -> LiveVoiceEvent.AudioDone(item)
        LiveEventType.RESPONSE_TRANSCRIPT_DELTA, LiveEventType.RESPONSE_TEXT_DELTA -> delta?.let { LiveVoiceEvent.TextDelta(item, it) }
        else -> null
    }
}

/** The one transport this client speaks: the live ALPN, Opus, mono, at the live session's sample rate. */
private fun LiveTransport.isSupportedLiveTransport(): Boolean =
    alpn == HostVoiceV2Wire.LIVE_ALPN && sampleRateHz == HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ &&
        channels == 1 && audioFormat == LiveAudioFormat.OPUS
