package ca.oculair.baken.data.voice.live.call

import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.device.FrameAudioCapture
import ca.oculair.baken.data.voice.audio.opus.OpusCodec
import ca.oculair.baken.data.voice.audio.pcm.VoiceAudioException
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.host.HostVoiceErrorCode
import ca.oculair.baken.data.voice.host.client.DeviceIntent
import ca.oculair.baken.data.voice.host.client.DeviceOwnership
import ca.oculair.baken.data.voice.host.client.HostVoiceLink
import ca.oculair.baken.data.voice.host.client.LiveVoiceStream
import ca.oculair.baken.data.voice.host.v2.DeviceSelectRequest
import ca.oculair.baken.data.voice.host.v2.base.CallSample
import ca.oculair.baken.data.voice.host.v2.base.EndProposalId
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2ErrorCode
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import ca.oculair.baken.data.voice.host.v2.base.VoiceAgentId
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.data.voice.host.v2.base.VoiceConversationId
import ca.oculair.baken.data.voice.host.v2.base.VoiceTurnId
import ca.oculair.baken.data.voice.host.v2.live.ItemType
import ca.oculair.baken.data.voice.host.v2.live.LiveAudioFormat
import ca.oculair.baken.data.voice.host.v2.live.LiveClientEvents
import ca.oculair.baken.data.voice.host.v2.live.LiveDrop
import ca.oculair.baken.data.voice.host.v2.live.LiveEndRequest
import ca.oculair.baken.data.voice.host.v2.live.LiveEvent
import ca.oculair.baken.data.voice.host.v2.live.LiveEventType
import ca.oculair.baken.data.voice.host.v2.live.LiveItem
import ca.oculair.baken.data.voice.host.v2.live.LiveItemId
import ca.oculair.baken.data.voice.host.v2.live.LiveStartRequest
import ca.oculair.baken.data.voice.host.v2.live.LiveStartResult
import ca.oculair.baken.data.voice.host.v2.live.LiveTransport
import ca.oculair.baken.data.voice.host.v2.turn.TurnFocus
import ca.oculair.baken.data.voice.host.v2.turn.TurnTarget
import ca.oculair.baken.data.voice.live.LiveVoiceDriver
import ca.oculair.baken.data.voice.live.LiveVoiceMark
import ca.oculair.baken.data.voice.live.LiveVoiceTiming
import ca.oculair.baken.data.voice.live.port.LiveVoiceCommand
import ca.oculair.baken.data.voice.live.port.LiveVoiceEvent
import ca.oculair.baken.data.voice.live.port.LiveVoiceContextUnavailable
import ca.oculair.baken.data.voice.live.port.LiveVoiceItemId
import ca.oculair.baken.data.voice.live.port.LiveVoiceRole
import ca.oculair.baken.data.voice.live.port.LiveVoiceSession
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.channelFlow
import ca.oculair.baken.data.voice.speaker.BargeInGate
import ca.oculair.baken.data.voice.speaker.LiveSpeakerCheck
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Where a call's timing marks go, with the host's call id once known. Content-free: ids, counts, milliseconds. */
fun interface LiveCallTrace {
    /** Records [timing] of call [callId] (null before `live.start` answered). */
    fun mark(callId: VoiceCallId?, timing: LiveVoiceTiming)
}

/**
 * Creates calls only on an advertised voice v2 host. Audio is opened by the driver. [bargeInGate] is asked
 * for each call: with an enrolled voice, the host's speech-started interrupts a playing reply only when
 * the gate admits the speaker (otherwise the client keeps playing and declines the barge-in).
 */
class HostLiveVoiceCalls(
    private val link: HostVoiceLink,
    private val audio: VoiceAudio,
    private val codec: OpusCodec,
    /** Receives each call's timing marks; ids, counts and milliseconds only. */
    private val trace: LiveCallTrace = LiveCallTrace { _, _ -> },
    private val bargeInGate: () -> BargeInGate? = { null },
) : LiveVoiceCalls {
    /** Whether the current host advertises the live protocol. */
    val available: Boolean get() = HostVoiceV2Wire.CAPABILITY in link.hostCapabilities

    override fun create(request: LiveVoiceCallRequest): LiveVoiceDriver? {
        if (!available) return null
        val agent = request.agentId?.let(::VoiceAgentId)
        val focus = agent?.let { id -> request.conversation?.let { TurnFocus(id, VoiceConversationId(it.value)) } }
        // The turn that led here lets the host seed the call with what the person already asked.
        val start = LiveStartRequest(
            turnId = request.seed.turn?.let { VoiceTurnId(it.value) },
            target = TurnTarget(agentId = agent, focus = focus),
        )
        lateinit var session: HostLiveVoiceSession
        val marks: (LiveVoiceTiming) -> Unit = { timing -> trace.mark(session.callId, timing) }
        session = HostLiveVoiceSession(link, start, ownership = request.ownership, trace = marks)
        val capture = FrameAudioCapture(audio::microphone)
        val speaker = request.speaker(audio.speaker())
        val gate = bargeInGate() ?: return LiveVoiceDriver(
            session, capture, speaker, codec, microphoneMuted = request.microphoneMuted, trace = marks,
        )
        val check = LiveSpeakerCheck(gate, HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ, BARGE_IN_WINDOW, BARGE_IN_WAIT)
        val player = PlayingTracker(speaker)
        val verified = VerifiedLiveSession(session, check, { player.playing }, session::declineBargeIn)
        return LiveVoiceDriver(
            verified, CheckedCapture(capture, check), player, codec, microphoneMuted = request.microphoneMuted, trace = marks,
        )
    }

    private companion object {
        /** One second of the call's microphone, pre-roll included, is judged. */
        const val BARGE_IN_WINDOW = HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ

        /** Judged 640 ms after the host's speech-started, or when the speech stops first. */
        const val BARGE_IN_WAIT = HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ * 640 / 1_000
    }
}

/**
 * One call over the host: `live.start`, then the live stream. Setup is bounded twice, by [setupTimeout] each: the
 * stream must open, and the host must then say `session.created`; a host that does neither fails the call with
 * [VoiceErrorCode.TIMED_OUT]. A call seeded with a turn must also start answering it within [answerTimeout] of
 * `session.created`, or it fails with [VoiceErrorCode.NOT_DELIVERED]: a handoff never ends in silence. Closing the
 * session releases the host's call slot. Setup marks go to [trace]: ids, counts and milliseconds only.
 */
internal class HostLiveVoiceSession(
    private val link: HostVoiceLink,
    private val request: LiveStartRequest,
    private val setupTimeout: Duration = 10.seconds,
    private val answerTimeout: Duration = 20.seconds,
    /** The call's standing with the host's voice device: what it may do when another device is active, and whether the host accepted it. */
    private val ownership: DeviceOwnership = DeviceOwnership.forCall(DeviceIntent.CLAIM),
    private val trace: (LiveVoiceTiming) -> Unit = {},
) : LiveVoiceSession {
    /** The host's id of the call, once `live.start` answered and until the call is closed. */
    var callId: VoiceCallId? = null
        private set
    private var stream: LiveVoiceStream? = null
    private var proposal: EndProposalId? = null

    override val events = flow<LiveVoiceEvent> {
        val clock = TimeSource.Monotonic.markNow()
        val turn = request.turnId?.value
        fun mark(mark: LiveVoiceMark, code: String? = null) =
            trace(LiveVoiceTiming(mark, null, clock.elapsedNow().inWholeMilliseconds, turn = turn, code = code))
        mark(LiveVoiceMark.START_REQUESTED)
        val connection = try {
            withTimeoutOrNull(setupTimeout) { open() } ?: throw VoiceAudioException(VoiceErrorCode.UNREACHABLE)
        } catch (refused: VoiceAudioException) {
            mark(LiveVoiceMark.FAILED, refused.code.name)
            throw refused
        }
        // The driver leaves connecting only on session.created: a stream that opens and stays silent is a failed setup;
        // a seeded call that is ready and never starts answering is a failed handoff.
        val stages = listOfNotNull(
            Stage(setupTimeout, VoiceErrorCode.TIMED_OUT, LiveVoiceMark.SESSION_READY) { it.type == LiveEventType.SESSION_CREATED },
            Stage(answerTimeout, VoiceErrorCode.NOT_DELIVERED, LiveVoiceMark.FIRST_RESPONSE) { it.type in RESPONSE_STARTS }
                .takeIf { turn != null },
        )
        val frames = connection.frames.map { json.decodeFromString<LiveEvent>(it) }
            .staged(stages, onPassed = { mark(it) }, onFailed = { mark(LiveVoiceMark.FAILED, it.name) })
        frames.collect { wire ->
            if (wire.type == LiveEventType.END_PROPOSED) proposal = wire.proposalId
            wire.item?.takeIf { it.type == ItemType.FUNCTION_CALL }?.let { row ->
                trace(LiveVoiceTiming(
                    LiveVoiceMark.HELPER, LiveVoiceItemId(row.id), clock.elapsedNow().inWholeMilliseconds,
                    turn = turn, code = row.phase?.wire,
                ))
            }
            publishWireEvent(connection, wire)
        }
    }

    private suspend fun FlowCollector<LiveVoiceEvent>.publishWireEvent(connection: LiveVoiceStream, wire: LiveEvent) {
        if (wire.type == LiveEventType.SESSION_CREATED) {
            connection.send(json.encodeToString(LiveEvent(LiveEventType.SESSION_UPDATE)))
            if (wire.chatContextUnavailable == true) emit(LiveVoiceContextUnavailable)
        }
        wire.toDriverEvent()?.let { emit(it) }
    }

    private suspend fun start(): LiveStartResult {
        val params = json.encodeToJsonElement(request).jsonObject
        val intent = ownership.spend()
        var result = link.call(HostVoiceV2Wire.LIVE_START, params)
        if (result.error == HostVoiceV2ErrorCode.STANDBY.wire && intent != DeviceIntent.NONE) {
            val selection = json.encodeToJsonElement(DeviceSelectRequest(takeover = intent == DeviceIntent.TAKE_OVER)).jsonObject
            if (link.call(HostVoiceV2Wire.DEVICE_SELECT, selection).success) {
                // The host took this device as its voice device: a loss from here on is this call's.
                ownership.accepted()
                result = link.call(HostVoiceV2Wire.LIVE_START, params)
            }
        }
        if (!result.success) throw VoiceAudioException(liveError(result.error))
        ownership.accepted()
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
        val wire = if (command is LiveVoiceCommand.Playback) command.toProgress() else listOfNotNull(command.toWire(proposal))
        wire.forEach { event -> stream?.send(json.encodeToString(event)) }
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
    "voice.v2.standby" -> VoiceErrorCode.DEVICE_NOT_SELECTED
    "voice.busy" -> VoiceErrorCode.BUSY
    else -> HostVoiceV2ErrorCode.fromWire(code)?.voiceCode ?: HostVoiceErrorCode.fromWire(code).voiceCode
}

/** The contract's per-item playback reports: what of each item played in all, and what of it was dropped now. */
private fun LiveVoiceCommand.Playback.toProgress(): List<LiveEvent> = progress.map { report ->
    LiveClientEvents.progress(
        LiveItemId(report.item.value), CallSample(report.played.value),
        report.dropped.map { LiveDrop(CallSample(it.start.value), CallSample(it.end.value)) },
        CallSample(report.buffered.value),
    )
}

private fun LiveEvent.toDriverEvent(): LiveVoiceEvent? = when (type) {
    LiveEventType.ITEM_DONE -> item?.toDone()
    LiveEventType.ERROR -> LiveVoiceEvent.Error(liveError(error?.code))
    else -> type.toSessionEvent() ?: toSpeechEvent() ?: toOutputEvent()
}

/** The session-level events that carry no payload. */
private fun LiveEventType.toSessionEvent(): LiveVoiceEvent? = when (this) {
    LiveEventType.SESSION_CREATED -> LiveVoiceEvent.Ready
    LiveEventType.RESPONSE_DONE -> LiveVoiceEvent.ResponseDone
    LiveEventType.END_PROPOSED -> LiveVoiceEvent.AutoEndProposed
    LiveEventType.ENDED -> LiveVoiceEvent.Ended
    else -> null
}

private fun LiveEvent.toSpeechEvent(): LiveVoiceEvent? = when (type) {
    LiveEventType.SPEECH_STARTED -> LiveVoiceEvent.SpeechStarted
    LiveEventType.SPEECH_STOPPED -> LiveVoiceEvent.SpeechStopped
    LiveEventType.USER_TRANSCRIPT_DELTA -> userWords()
    else -> null
}

/** The person's words as recognised so far: what the voice card shows while they speak, until the item's final transcript. */
private fun LiveEvent.userWords(): LiveVoiceEvent? {
    val item = itemId ?: return null
    val words = delta?.takeIf { it.isNotEmpty() } ?: return null
    return LiveVoiceEvent.UserWordsDelta(LiveVoiceItemId(item), VoiceText(words))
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

/** A finished message row: who said it and what, as heard. Helper rows are not messages and are not shown. */
private fun LiveItem.toDone(): LiveVoiceEvent? {
    if (type != ItemType.MESSAGE) return null
    val speaker = when (role) {
        "user" -> LiveVoiceRole.USER
        "assistant" -> LiveVoiceRole.ASSISTANT
        else -> return null
    }
    return LiveVoiceEvent.ItemDone(LiveVoiceItemId(id), speaker, transcript?.let(::VoiceText))
}

/** The events that show the host started answering. */
private val RESPONSE_STARTS = setOf(LiveEventType.RESPONSE_CREATED, LiveEventType.RESPONSE_AUDIO_DELTA)

/** One setup deadline: an event matching [reached] must arrive within [limit] of the previous stage, else the call fails with [code]. */
private class Stage(val limit: Duration, val code: VoiceErrorCode, val mark: LiveVoiceMark, val reached: (LiveEvent) -> Boolean)

/**
 * Passes every event through while it holds [stages] in order to their deadlines; after the last, no deadline applies.
 * A missed deadline fails the flow with a [VoiceAudioException] of the stage's code.
 */
private fun Flow<LiveEvent>.staged(
    stages: List<Stage>,
    onPassed: (LiveVoiceMark) -> Unit,
    onFailed: (VoiceErrorCode) -> Unit,
): Flow<LiveEvent> = channelFlow {
    var index = 0
    fun arm(): Job? = stages.getOrNull(index)?.let { stage ->
        launch {
            delay(stage.limit)
            onFailed(stage.code)
            throw VoiceAudioException(stage.code)
        }
    }
    var watchdog = arm()
    collect { event ->
        val stage = stages.getOrNull(index)
        if (stage != null && stage.reached(event)) {
            watchdog?.cancel()
            onPassed(stage.mark)
            index++
            watchdog = arm()
        }
        send(event)
    }
    watchdog?.cancel()
}
