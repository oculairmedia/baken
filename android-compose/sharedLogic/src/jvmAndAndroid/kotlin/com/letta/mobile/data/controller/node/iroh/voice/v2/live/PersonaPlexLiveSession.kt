package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Wire
import com.letta.mobile.data.voice.live.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceEvent
import com.letta.mobile.data.voice.live.LiveVoiceItemId
import com.letta.mobile.data.voice.live.LiveVoiceSampleRange
import com.letta.mobile.data.voice.live.LiveVoiceSession
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The host's [LiveVoiceSession] over a [DuplexLink] to the PersonaPlex duplex server: the Realtime-shaped commands the
 * client sends become the server's frames (`0x01` Opus in, `0x08` playback acks), and the server's frames (`0x00`
 * handshake, `0x01` Opus out, `0x02` text, `0x07` events) become the Realtime-shaped events. Every position the
 * client sees or sends is an integer sample count at 24 kHz; the server speaks seconds, converted here and only here.
 *
 * Mapping:
 * - `AppendAudio` -> `0x01` (dropped before the handshake: the server wants no audio before it);
 *   `SessionUpdate` and `CommitAudio` -> nothing (the persona is the host's, the turn-taking is the model's).
 * - `Playback`, `Truncate` -> one ack with the stream seconds consumed, played, and the dropped ranges since the last,
 *   held until the server's `playback` event has named the epoch every ack must carry. `CancelResponse` marks the
 *   unplayed rest of the output dropped in that ack and ends the item with `ResponseDone`.
 * - server `playback` event -> stored epoch and frame length; `flush` -> [LiveVoiceEvent.Flush]; `helper` progress ->
 *   user speech started (`paused`) / stopped (`resumed`, `interrupted`) and the response's end (`played`, `refused`,
 *   `failed`, `dropped`, `cancelled`, `interrupted`).
 * - `0x05` error -> [LiveVoiceEvent.Error] and the end of the call; the socket ending -> [LiveVoiceEvent.Ended].
 * - `End` -> closes the socket and emits [LiveVoiceEvent.Ended].
 *
 * Events are delivered once, to one collector, in order. Audio and text are never logged or kept.
 */
internal class PersonaPlexLiveSession(
    private val link: DuplexLink,
    scope: CoroutineScope,
) : LiveVoiceSession {
    private val out = Channel<LiveVoiceEvent>(Channel.UNLIMITED)
    private val state = SessionState()
    private val pump: Job

    override val events: Flow<LiveVoiceEvent> = out.receiveAsFlow()

    init {
        pump = scope.launch {
            try {
                link.incoming.collect { frame -> if (!handle(frame)) return@collect }
                finish(null)
            } finally {
                out.close()
            }
        }
    }

    override suspend fun send(command: LiveVoiceCommand) {
        when (command) {
            is LiveVoiceCommand.AppendAudio -> if (state.ready) link.send(DuplexFrame.Audio(command.audio))
            LiveVoiceCommand.SessionUpdate, LiveVoiceCommand.CommitAudio, LiveVoiceCommand.CancelAutoEnd -> Unit
            is LiveVoiceCommand.Playback -> ack(state.noteReport(command.played, command.dropped))
            is LiveVoiceCommand.Truncate -> ack(state.noteTruncate(command.position))
            LiveVoiceCommand.CancelResponse -> {
                ack(state.noteCancel())
                done()
            }
            LiveVoiceCommand.End -> finish(null)
        }
    }

    override suspend fun close() {
        pump.cancel()
        link.close()
        out.close()
    }

    /** Handles one server frame; false once the call is over. */
    private suspend fun handle(frame: DuplexFrame): Boolean {
        when (frame) {
            DuplexFrame.Handshake -> {
                state.ready = true
                out.send(LiveVoiceEvent.Ready)
            }
            is DuplexFrame.Audio -> {
                state.noteOutputFrame()
                out.send(LiveVoiceEvent.AudioDelta(state.item, frame.bytes))
            }
            is DuplexFrame.Text -> out.send(LiveVoiceEvent.TextDelta(state.item, frame.text))
            DuplexFrame.Error -> {
                finish(VoiceErrorCode.ENGINE_FAILED)
                return false
            }
            is DuplexFrame.Event -> event(frame.json)
            DuplexFrame.Ping, is DuplexFrame.Ack, DuplexFrame.Unknown -> Unit
        }
        return true
    }

    private suspend fun event(json: JsonObject) {
        when (json.string(TYPE)) {
            PLAYBACK -> {
                state.epoch = json.long(EPOCH)
                json.number(FRAME_S)?.let { state.frameSamples = seconds(it).coerceAtLeast(1L) }
                ack(state.pending())
            }
            FLUSH -> {
                val from = json.number(FROM) ?: return
                val to = json.number(TO) ?: return
                if (to >= from) out.send(LiveVoiceEvent.Flush(LiveVoiceSampleRange(SamplePosition(seconds(from)), SamplePosition(seconds(to)))))
            }
            HELPER -> helper(json.string(WHAT))
        }
    }

    private suspend fun helper(what: String?) {
        when (what) {
            PAUSED -> out.send(LiveVoiceEvent.SpeechStarted)
            RESUMED -> out.send(LiveVoiceEvent.SpeechStopped)
            INTERRUPTED -> {
                out.send(LiveVoiceEvent.SpeechStopped)
                done()
            }
            PLAYED, REFUSED, FAILED, DROPPED, CANCELLED -> done()
        }
    }

    private suspend fun done() {
        out.send(LiveVoiceEvent.ResponseDone)
        state.nextItem()
    }

    private suspend fun finish(error: VoiceErrorCode?) {
        if (!state.finish()) return
        error?.let { out.send(LiveVoiceEvent.Error(it)) }
        out.send(LiveVoiceEvent.Ended)
        link.close()
        out.close()
    }

    private suspend fun ack(report: AckReport?) {
        if (report == null) return
        val epoch = state.epoch ?: return
        link.send(DuplexFrame.Ack(report.toJson(epoch)))
    }

    private fun seconds(value: Double): Long = (value * HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ).roundToLong()

    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.number(name: String): Double? = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull

    private fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

    private companion object {
        const val TYPE = "type"
        const val EPOCH = "epoch"
        const val FRAME_S = "frame_s"
        const val FROM = "from"
        const val TO = "to"
        const val WHAT = "what"
        const val PLAYBACK = "playback"
        const val FLUSH = "flush"
        const val HELPER = "helper"
        const val PAUSED = "paused"
        const val RESUMED = "resumed"
        const val INTERRUPTED = "interrupted"
        const val PLAYED = "played"
        const val REFUSED = "refused"
        const val FAILED = "failed"
        const val DROPPED = "dropped"
        const val CANCELLED = "cancelled"
    }
}

/** What an ack carries, in samples; the seconds are made only when it is written. */
internal class AckReport(
    /** Samples consumed (played plus dropped) since the call started. */
    val position: Long,
    /** Samples actually played. */
    val played: Long,
    /** The dropped ranges since the previous ack, `[start, end)` in samples. */
    val dropped: List<LiveVoiceSampleRange>,
) {
    /** The server's JSON ack for [epoch]: seconds at the output rate. */
    fun toJson(epoch: Long): JsonObject {
        val rate = HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ.toDouble()
        return buildJsonObject {
            put("epoch", epoch)
            put("pos", position / rate)
            put("played", played / rate)
            put(
                "drops",
                buildJsonArray {
                    dropped.forEach { range ->
                        add(buildJsonArray { add(JsonPrimitive(range.start.value / rate)); add(JsonPrimitive(range.end.value / rate)) })
                    }
                },
            )
            put("buf", 0.0)
        }
    }
}

/** The relay's bookkeeping for one call: handshake, epoch, items, output and playback counts. */
private class SessionState {
    @Volatile var ready = false
    @Volatile var epoch: Long? = null
    @Volatile var frameSamples: Long = DEFAULT_FRAME_SAMPLES
    private var finished = false
    private var itemSeq = 1
    private var emitted = 0L
    private var position = 0L
    private var played = 0L
    private var unreported = mutableListOf<LiveVoiceSampleRange>()
    private var dirty = false

    val item: LiveVoiceItemId @Synchronized get() = LiveVoiceItemId("item-$itemSeq")

    @Synchronized fun nextItem() {
        itemSeq++
    }

    @Synchronized fun noteOutputFrame() {
        emitted += frameSamples
    }

    /** Marks the call over; true only the first time. */
    @Synchronized fun finish(): Boolean = !finished.also { finished = true }

    @Synchronized fun noteReport(playedRanges: List<LiveVoiceSampleRange>, droppedRanges: List<LiveVoiceSampleRange>): AckReport? {
        playedRanges.forEach { played += it.end.value - it.start.value; position = maxOf(position, it.end.value) }
        droppedRanges.forEach { position = maxOf(position, it.end.value); unreported += it }
        return take(playedRanges.isNotEmpty() || droppedRanges.isNotEmpty())
    }

    @Synchronized fun noteTruncate(at: SamplePosition): AckReport? {
        played = maxOf(played, at.value)
        position = maxOf(position, at.value)
        return take(true)
    }

    @Synchronized fun noteCancel(): AckReport? {
        if (emitted > position) unreported += LiveVoiceSampleRange(SamplePosition(position), SamplePosition(emitted))
        position = maxOf(position, emitted)
        return take(true)
    }

    /** The ack owed since the epoch arrived, if anything was reported before it. */
    @Synchronized fun pending(): AckReport? = take(dirty)

    private fun take(changed: Boolean): AckReport? {
        if (changed) dirty = true
        if (!dirty || epoch == null) return null
        val report = AckReport(position, played, unreported.toList())
        unreported = mutableListOf()
        dirty = false
        return report
    }

    private companion object {
        /** 80 ms at 24 kHz, until the server's `playback` event names the frame length. */
        const val DEFAULT_FRAME_SAMPLES = 1_920L
    }
}
