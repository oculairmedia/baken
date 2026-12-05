package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.voice.audio.opus.OpusCodec
import com.letta.mobile.data.voice.audio.opus.OpusDecoder
import com.letta.mobile.data.voice.audio.opus.OpusEncoder
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.CallEndReason
import com.letta.mobile.data.voice.host.v2.live.ClientEndReason
import com.letta.mobile.data.voice.host.v2.live.ItemPhase
import com.letta.mobile.data.voice.host.v2.live.ItemType
import com.letta.mobile.data.voice.host.v2.live.LiveAudioFormat
import com.letta.mobile.data.voice.host.v2.live.LiveError
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveItem
import com.letta.mobile.data.voice.host.v2.live.LiveResponse
import com.letta.mobile.data.voice.host.v2.live.LiveSession
import com.letta.mobile.data.voice.host.v2.live.LiveSessionConfig
import com.letta.mobile.data.voice.host.v2.live.ResponseStatus
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The host's end of one live call over a [DuplexLink] to the PersonaPlex/Moshi duplex server, as a [LiveSession]: [send] takes
 * the client's Realtime-shaped events and [events] are the host's, ending with `voice.ended`. The client side is pcm16 at 24 kHz
 * in base64; the server side is Ogg/Opus, transcoded here through [codec]. Every position the client sees or sends is an
 * integer sample count; the server's seconds are converted in [DuplexPlayback] and only there.
 *
 * Mapping (the contract's adapter notes): handshake `0x00` -> `session.created`; Opus out `0x01` -> `response.created` once per
 * reply, then `response.audio.delta` with its item sample offset; text `0x02` -> `response.audio_transcript.delta`; event
 * `playback` -> the epoch acks carry; `flush` -> `input_audio_buffer.speech_started` (a confirmed interruption) and the reply's
 * `response.done` as incomplete; `helper` -> a `function_call` timeline row; error `0x05` -> `error` and the end. Client
 * `input_audio_buffer.append` -> Opus `0x01` (none before the handshake); `conversation.item.truncate`,
 * `output_audio_buffer.progress` and `response.cancel` -> acks `0x08`; `voice.end` -> the end.
 * Events go to one collector, in order. Audio and text are never logged or kept.
 */
internal class PersonaPlexLiveSession(
    override val callId: VoiceCallId,
    private val link: DuplexLink,
    codec: OpusCodec,
    scope: CoroutineScope,
) : LiveSession {
    private val out = Channel<LiveEvent>(Channel.UNLIMITED)
    private val playback = DuplexPlayback()
    private val replies = ReplyState()
    private val output = ReplyEvents(replies, playback, ::emit)
    private val encoder: OpusEncoder = codec.newEncoder(HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ)
    private val decoder: OpusDecoder = codec.newDecoder(HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ)
    private val pump: Job

    override val events: Flow<LiveEvent> = out.receiveAsFlow()

    init {
        pump = scope.launch {
            try {
                link.incoming.collect { frame -> handle(frame) }
                finish(CallEndReason.ERROR, null)
            } finally {
                out.close()
            }
        }
    }

    override suspend fun send(event: LiveEvent) {
        when (event.type) {
            LiveEventType.SESSION_UPDATE -> emit(LiveEvent(type = LiveEventType.SESSION_UPDATED, session = config()))
            LiveEventType.AUDIO_APPEND -> append(event.audio)
            LiveEventType.ITEM_TRUNCATE -> truncate(event)
            LiveEventType.PLAYBACK_PROGRESS -> progress(event)
            LiveEventType.RESPONSE_CANCEL -> {
                ack(playback.cancel())
                replies.current()?.let { output.done(it, ResponseStatus.CANCELLED) }
            }
            LiveEventType.END -> finish(CallEndReason.CLIENT_END, null)
            else -> Unit
        }
    }

    override suspend fun end(reason: ClientEndReason) {
        finish(CallEndReason.CLIENT_END, null)
    }

    /** Stops the session's work without an end event: the transport went away. */
    fun close() {
        pump.cancel()
        out.close()
        release()
    }

    private suspend fun append(audio: String?) {
        if (!replies.ready || audio == null) return
        val bytes = runCatching { Base64.decode(audio) }.getOrNull() ?: return
        if (bytes.size > HostVoiceV2Wire.MAX_LIVE_AUDIO_BYTES) return
        val encoded = encoder.encode(pcm16ToShorts(bytes))
        if (encoded.isNotEmpty()) link.send(DuplexFrame.Audio(encoded))
    }

    private suspend fun truncate(event: LiveEvent) {
        val item = event.itemId ?: return
        val end = event.audioEndSample ?: return
        ack(playback.truncate(item, end.value))
        emit(
            LiveEvent(
                type = LiveEventType.ITEM_TRUNCATED, itemId = item, contentIndex = 0,
                audioEndSample = CallSample(minOf(end.value, playback.lengthOf(item))),
            ),
        )
    }

    private suspend fun progress(event: LiveEvent) {
        val item = event.itemId ?: return
        ack(playback.progress(item, event.playedSample?.value ?: 0L, event.dropped.orEmpty()))
    }

    private suspend fun handle(frame: DuplexFrame) {
        when (frame) {
            DuplexFrame.Handshake -> if (replies.becomeReady()) {
                emit(LiveEvent(type = LiveEventType.SESSION_CREATED, session = config()))
            }
            is DuplexFrame.Audio -> output.audio(decoder.decode(frame.bytes))
            is DuplexFrame.Text -> replies.current()?.let { reply ->
                emit(
                    LiveEvent(
                        type = LiveEventType.RESPONSE_TRANSCRIPT_DELTA,
                        responseId = reply.responseId, itemId = reply.itemId, delta = frame.text,
                    ),
                )
            }
            DuplexFrame.Error -> finish(CallEndReason.ERROR, HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE.wire)
            is DuplexFrame.Event -> serverEvent(frame.json)
            DuplexFrame.Ping, is DuplexFrame.Ack, DuplexFrame.Unknown -> Unit
        }
    }

    private suspend fun serverEvent(json: JsonObject) {
        when (json.string(TYPE)) {
            PLAYBACK -> ack(playback.epoch(json.long(EPOCH)))
            FLUSH -> replies.current()?.let { reply ->
                emit(LiveEvent(type = LiveEventType.SPEECH_STARTED, itemId = reply.itemId))
                output.done(reply, ResponseStatus.INCOMPLETE)
            }
            HELPER -> output.helper(json)
        }
    }

    private suspend fun finish(reason: CallEndReason, error: String?) {
        if (!replies.end()) return
        error?.let { emit(LiveEvent(type = LiveEventType.ERROR, error = LiveError(code = it))) }
        emit(LiveEvent(type = LiveEventType.ENDED, reason = reason.wire))
        out.close()
        runCatching { link.close() }
        release()
    }

    private fun release() {
        runCatching { encoder.close() }
        runCatching { decoder.close() }
    }

    private suspend fun ack(report: DuplexAck?) {
        val epoch = playback.epoch ?: return
        report?.let { link.send(DuplexFrame.Ack(it.toJson(epoch))) }
    }

    /** Queues [event]; after the end it is dropped. */
    private fun emit(event: LiveEvent) {
        out.trySend(event)
    }

    private fun config() = LiveSessionConfig(
        callId = callId,
        inputAudioFormat = LiveAudioFormat.PCM16,
        outputAudioFormat = LiveAudioFormat.PCM16,
        sampleRateHz = HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ,
    )

    private companion object {
        const val TYPE = "type"
        const val EPOCH = "epoch"
        const val PLAYBACK = "playback"
        const val FLUSH = "flush"
        const val HELPER = "helper"
    }
}

/**
 * The host-to-client events of the agent's replies: a reply's start, its audio deltas with their item sample offsets, its end,
 * and the helper timeline rows. Events go out through [emit] in the order they are made.
 */
private class ReplyEvents(
    private val replies: ReplyState,
    private val playback: DuplexPlayback,
    private val emit: (LiveEvent) -> Unit,
) {
    /** Decoded reply [samples]: a new reply starts `response.created` and its item, then one `response.audio.delta`. */
    fun audio(samples: ShortArray) {
        if (samples.isEmpty()) return
        val (reply, created) = replies.speaking()
        if (created) {
            emit(LiveEvent(type = LiveEventType.RESPONSE_CREATED, response = LiveResponse(reply.responseId)))
            val item = LiveItem(id = reply.itemId, type = ItemType.MESSAGE, role = ASSISTANT)
            emit(LiveEvent(type = LiveEventType.ITEM_CREATED, item = item))
        }
        val offset = playback.deliver(reply.itemId, samples.size)
        emit(
            LiveEvent(
                type = LiveEventType.RESPONSE_AUDIO_DELTA, responseId = reply.responseId, itemId = reply.itemId,
                contentIndex = 0, sampleOffset = CallSample(offset), delta = Base64.encode(shortsToPcm16(samples)),
            ),
        )
    }

    /** Ends [reply] with [status]: its audio total, then `response.done`. Ending it twice says nothing the second time. */
    fun done(reply: Reply, status: ResponseStatus) {
        if (!replies.finish(reply)) return
        emit(
            LiveEvent(
                type = LiveEventType.RESPONSE_AUDIO_DONE, responseId = reply.responseId, itemId = reply.itemId,
                contentIndex = 0, audioSamples = CallSample(playback.lengthOf(reply.itemId)),
            ),
        )
        emit(LiveEvent(type = LiveEventType.RESPONSE_DONE, response = LiveResponse(reply.responseId, status)))
    }

    /** A server `helper` event as a `function_call` timeline row; its answer only on `ready` and `spoken`, bounded. */
    fun helper(json: JsonObject) {
        val id = json.string(ID) ?: return
        val phase = ItemPhase.entries.firstOrNull { it.wire == json.string(WHAT) } ?: ItemPhase.UNKNOWN
        val answer = json.string(ANSWER)?.takeIf { phase == ItemPhase.READY || phase == ItemPhase.SPOKEN }
        val item = LiveItem(
            id = "helper-$id", type = ItemType.FUNCTION_CALL, name = json.string(KIND), phase = phase,
            text = answer?.take(HostVoiceV2Wire.MAX_ROW_TEXT_CHARS),
        )
        emit(LiveEvent(type = LiveEventType.ITEM_CREATED, item = item))
    }

    private companion object {
        const val ASSISTANT = "assistant"
        const val ID = "id"
        const val WHAT = "what"
        const val KIND = "kind"
        const val ANSWER = "answer"
    }
}

/** A string field of a server JSON event, or null. */
private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** A whole-number field of a server JSON event, or null. */
private fun JsonObject.long(name: String): Long? =
    (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }

/** One reply of the agent: its response id and its audio item id. */
internal data class Reply(val responseId: String, val itemId: String)

/** Whether the call is ready and over, and the reply being spoken; all methods are atomic. */
private class ReplyState {
    private var readyFlag = false
    private var ended = false
    private var sequence = 0
    private var reply: Reply? = null

    val ready: Boolean @Synchronized get() = readyFlag && !ended

    /** Marks the call ready; true only the first time. */
    @Synchronized fun becomeReady(): Boolean = !readyFlag.also { readyFlag = true }

    /** The reply being spoken, or null. */
    @Synchronized fun current(): Reply? = reply

    /** The reply being spoken, starting one if none is; the flag says whether it was just started. */
    @Synchronized fun speaking(): Pair<Reply, Boolean> {
        reply?.let { return it to false }
        sequence++
        return Reply("resp-$sequence", "item-$sequence").also { reply = it } to true
    }

    /** Ends [finished]; false when it already ended. */
    @Synchronized fun finish(finished: Reply): Boolean {
        if (reply != finished) return false
        reply = null
        return true
    }

    /** Marks the call over; true only the first time. */
    @Synchronized fun end(): Boolean = !ended.also { ended = true }
}

/** Little-endian 16-bit PCM bytes as samples; a trailing odd byte is dropped. */
internal fun pcm16ToShorts(bytes: ByteArray): ShortArray =
    ShortArray(bytes.size / 2) { i -> ((bytes[2 * i].toInt() and BYTE) or (bytes[2 * i + 1].toInt() shl BITS)).toShort() }

/** Samples as little-endian 16-bit PCM bytes. */
internal fun shortsToPcm16(samples: ShortArray): ByteArray {
    val bytes = ByteArray(samples.size * 2)
    samples.forEachIndexed { i, sample ->
        bytes[2 * i] = (sample.toInt() and BYTE).toByte()
        bytes[2 * i + 1] = (sample.toInt() shr BITS).toByte()
    }
    return bytes
}

private const val BYTE = 0xFF
private const val BITS = 8
