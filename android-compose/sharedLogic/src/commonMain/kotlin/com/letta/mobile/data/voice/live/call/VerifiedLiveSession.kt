package com.letta.mobile.data.voice.live.call

import com.letta.mobile.data.voice.AudioLevel
import com.letta.mobile.data.voice.audio.AudioCapture
import com.letta.mobile.data.voice.audio.AudioChunk
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.PlaybackProgress
import com.letta.mobile.data.voice.live.port.LiveVoiceCommand
import com.letta.mobile.data.voice.live.port.LiveVoiceEvent
import com.letta.mobile.data.voice.live.port.LiveVoiceItemId
import com.letta.mobile.data.voice.live.port.LiveVoiceSession
import com.letta.mobile.data.voice.speaker.LiveSpeakerCheck
import com.letta.mobile.data.voice.speaker.SpeakerVerdict
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Where the check of one host speech-started stands. */
private enum class CheckState { IDLE, CHECKING, CHECKING_STOPPED }

/**
 * A live session whose host speech-started is checked against the enrolled voice while the reply is
 * [playing]. The driver never sees a speech-started the check refuses: playback goes on and the host is
 * told to continue ([decline], `voice.barge_in.declined`, with the reply's item). An admitted one reaches
 * the driver late but otherwise unchanged, followed by the speech-stopped the host sent meanwhile, so the
 * barge-in proceeds exactly as without enrollment. Speech-started while nothing plays passes at once.
 */
internal class VerifiedLiveSession(
    private val inner: LiveVoiceSession,
    private val check: LiveSpeakerCheck,
    private val playing: () -> Boolean,
    private val decision: (LiveVoiceItemId?, String) -> Unit = { _, _ -> },
    private val decline: suspend (LiveVoiceItemId?) -> Unit,
) : LiveVoiceSession {
    private val state = MutableStateFlow(CheckState.IDLE)

    override val events: Flow<LiveVoiceEvent> = channelFlow {
        var item: LiveVoiceItemId? = null
        inner.events.collect { event ->
            if (event is LiveVoiceEvent.AudioDelta) item = event.itemId
            when (event) {
                LiveVoiceEvent.SpeechStarted -> when {
                    state.value != CheckState.IDLE -> Unit // the same speech, still being checked
                    playing() -> {
                        state.value = CheckState.CHECKING
                        val window = check.propose()
                        val reply = item
                        launch {
                            val verdict = check.verdict(window.await())
                            val prior = state.getAndUpdate { CheckState.IDLE }
                            decision(reply, verdict.name)
                            if (verdict == SpeakerVerdict.OTHER) return@launch decline(reply)
                            send(LiveVoiceEvent.SpeechStarted)
                            if (prior == CheckState.CHECKING_STOPPED) send(LiveVoiceEvent.SpeechStopped)
                        }
                    }
                    else -> {
                        decision(item, "NO_PLAYBACK")
                        send(event)
                    }
                }
                LiveVoiceEvent.SpeechStopped -> if (state.compareAndSet(CheckState.CHECKING, CheckState.CHECKING_STOPPED)) {
                    check.now()
                } else if (state.value == CheckState.IDLE) {
                    send(event)
                }
                else -> send(event)
            }
        }
    }

    override suspend fun send(command: LiveVoiceCommand) = inner.send(command)

    override suspend fun close() {
        check.wipe()
        inner.close()
    }
}

/** The call's microphone, every captured block also heard by [check] (16-bit little-endian PCM). */
internal class CheckedCapture(private val capture: AudioCapture, private val check: LiveSpeakerCheck) : AudioCapture {
    override fun capture(format: PcmFormat): Flow<AudioChunk> = flow {
        // A sample split across two chunks keeps its first byte here until the next chunk.
        var pending: Byte? = null
        capture.capture(format).collect { chunk ->
            val bytes = pending?.let { byteArrayOf(it) + chunk.bytes } ?: chunk.bytes
            val samples = ShortArray(bytes.size / 2) { i ->
                ((bytes[2 * i].toInt() and BYTE) or (bytes[2 * i + 1].toInt() shl Byte.SIZE_BITS)).toShort()
            }
            pending = if (bytes.size % 2 == 1) bytes.last() else null
            check.heard(samples)
            samples.fill(0)
            emit(chunk)
        }
    }

    private companion object {
        const val BYTE = 0xff
    }
}

/** The call's speaker, telling whether reply audio is still waiting to be heard (submitted, not yet rendered). */
internal class PlayingTracker(private val player: AudioPlayer) : AudioPlayer by player {
    private val open = MutableStateFlow(false)
    private val submitted = MutableStateFlow(0L)
    private val rendered = MutableStateFlow(0L)

    /** Whether the reply is playing: a stream is open and holds audio not yet rendered. */
    val playing: Boolean get() = open.value && submitted.value > rendered.value

    override suspend fun playTracked(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit, onPlayed: (PlaybackProgress) -> Unit) {
        submitted.value = 0
        rendered.value = 0
        open.value = true
        try {
            val counted = chunks.onEach { chunk -> submitted.update { it + chunk.samples.size } }
            player.playTracked(counted, onLevel) { progress ->
                rendered.update { maxOf(it, progress.played) }
                onPlayed(progress)
            }
        } finally {
            open.value = false
        }
    }
}
