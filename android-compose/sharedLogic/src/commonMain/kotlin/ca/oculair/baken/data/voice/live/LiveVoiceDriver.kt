package ca.oculair.baken.data.voice.live

import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.AudioCapture
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.audio.opus.OpusCodec
import ca.oculair.baken.data.voice.audio.opus.OpusDecoder
import ca.oculair.baken.data.voice.audio.pcm.VoiceAudioException
import ca.oculair.baken.data.voice.live.capture.CaptureEncoding
import ca.oculair.baken.data.voice.live.capture.CaptureFormat
import ca.oculair.baken.data.voice.live.capture.CaptureSink
import ca.oculair.baken.data.voice.live.capture.LiveMicrophone
import ca.oculair.baken.data.voice.live.output.LiveOutput
import ca.oculair.baken.data.voice.live.port.LiveVoiceCommand
import ca.oculair.baken.data.voice.live.port.LiveVoiceEvent
import ca.oculair.baken.data.voice.live.port.LiveVoiceContextUnavailable
import ca.oculair.baken.data.voice.live.port.LiveVoiceItemId
import ca.oculair.baken.data.voice.live.port.LiveVoiceRole
import ca.oculair.baken.data.voice.live.port.LiveVoiceSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val MS_PER_SECOND = 1000

/** What a live call is doing, for the voice band and the chat bar. */
enum class LiveVoicePhase {
    /** The session is opening; no audio flows yet. */
    CONNECTING,

    /** The microphone is open and nobody is speaking. */
    LISTENING,

    /** The host hears the person speaking. */
    HEARING,

    /** The person stopped; the host is preparing its answer. */
    THINKING,

    /** Answer audio is being played. */
    SPEAKING,

    /** The call is over. */
    ENDED,
}

/** How a call ended; the driver returns it from [LiveVoiceDriver.run]. */
sealed interface LiveVoiceOutcome {
    /** The call ended normally: the person ended it, or the host did ([byHost]). */
    data class Ended(
        /** Whether the host ended it (including an accepted auto-end proposal). */
        val byHost: Boolean,
    ) : LiveVoiceOutcome

    /** The host is busy; this session is terminal and nothing was heard or played. */
    data object Busy : LiveVoiceOutcome

    /** The call failed with a code from the closed [VoiceErrorCode] set. */
    data class Failed(
        /** Why. */
        val code: VoiceErrorCode,
    ) : LiveVoiceOutcome
}

/** What a [LiveVoiceDriver] publishes. Its [toString] carries no text or audio. */
data class LiveVoiceState(
    /** What the call is doing. */
    val phase: LiveVoicePhase = LiveVoicePhase.CONNECTING,
    /** Whether the host proposed ending the call and the proposal was not cancelled. */
    val autoEndProposed: Boolean = false,
    /** Microphone loudness, 0..1. */
    val inputLevel: Float = 0f,
    /** Loudness of the audio being played, 0..1. */
    val outputLevel: Float = 0f,
    /** The words of the answer in progress, for display only; never log them. */
    val caption: VoiceText? = null,
    /**
     * The person's words: those of the turn in progress as recognised so far, then, once it is finished, as the host
     * transcribed it; display only, never log them.
     */
    val transcript: VoiceText? = null,
    /** The host detected speech, no words of it have arrived yet, and it has not finished transcribing it. */
    val awaitingTranscript: Boolean = false,
) {
    override fun toString(): String = "LiveVoiceState(phase=$phase, autoEndProposed=$autoEndProposed)"
}

/** A finished turn's words: the person's become the transcript, the agent's (as heard) the caption; none or blank change nothing. */
internal fun LiveVoiceState.withFinishedWords(item: LiveVoiceEvent.ItemDone): LiveVoiceState {
    val text = item.text?.takeUnless { it.isBlank } ?: return this
    return if (item.role == LiveVoiceRole.USER) copy(transcript = text) else copy(caption = text)
}

/** Audio and timing choices of a call. */
data class LiveVoiceConfig(
    /** Sample rate both directions are exchanged at; the Opus seam defaults to 24 kHz mono. */
    val sampleRateHz: Int = 24_000,
    /** Length of each encoded input block. */
    val frameMs: Int = 80,
    /** Played samples accumulate to this many before they are reported, so acks are not per device tick. */
    val reportEverySamples: Int = 2_400,
    /** Longest wait for the host to take the final commands and for the transport to close. */
    val closeTimeout: Duration = 3.seconds,
) {
    init {
        require(sampleRateHz > 0 && frameMs > 0 && reportEverySamples > 0)
    }

    /** Samples in one encoded input block. */
    val blockSamples: Int get() = sampleRateHz * frameMs / MS_PER_SECOND

}

/**
 * Runs one host-relayed full-duplex call: the microphone is captured, Opus-encoded and appended to
 * [session]; the host's audio deltas are Opus-decoded and played through [player] with the device's
 * rendered-sample progress, which is the only source of "played".
 *
 * One call per driver: [run] returns when the call ends. Everything runs in the one coroutine scope
 * [run] opens, so cancelling [run] (or the call ending) leaves no worker behind, and no timer or
 * polling loop exists: every step is driven by a host event, a capture block or a player callback.
 *
 * Accounting (see [PlaybackLedger]): "played" is what the device rendered, never above what was
 * submitted and never decreasing. A barge-in (the host's speech-started event, or [interrupt])
 * stops the player at once, then tells the host, in order: `response.cancel` if the response is
 * still being produced, the played and dropped ranges, and a truncate of each affected item at its
 * last rendered sample (item-relative integer samples). A host flush drops the queued remainder and
 * reports it; the flush stops the output and drops everything not yet rendered (a superset of the
 * flushed range), and reports exactly that. Audio that arrives for a truncated item, or inside a flushed range, is decoded only to
 * count it, reported dropped, and not played.
 *
 * The microphone follows [microphoneMuted]: muted, silence is sent so the host's clock keeps running.
 */
class LiveVoiceDriver(
    private val session: LiveVoiceSession,
    private val capture: AudioCapture,
    private val player: AudioPlayer,
    private val codec: OpusCodec,
    private val config: LiveVoiceConfig = LiveVoiceConfig(),
    private val microphoneMuted: StateFlow<Boolean> = MutableStateFlow(false),
    private val codecDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Receives the call's timing marks (ids, counts and milliseconds only). */
    private val trace: (LiveVoiceTiming) -> Unit = {},
    /** The monotonic clock the marks are timed on. */
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private sealed interface Input {
        class Host(val event: LiveVoiceEvent) : Input

        class Rendered(val epoch: Int) : Input

        class PlayerFailed(val epoch: Int) : Input

        class Failed(val code: VoiceErrorCode, val transportDown: Boolean = false) : Input

        data object Interrupt : Input

        data object CancelAutoEnd : Input

        data object End : Input

        data object CommitAudio : Input

        data object ClearAudio : Input
    }

    // Callbacks and thread-safe presses use trySend, so a bounded SUSPEND channel would lose messages
    // when full just like a drop policy. Host audio must reach the ledger, and End and barge-in must not be lost.
    // overflow: unbounded to preserve all events in reactor order; a stalled reactor can grow memory usage.
    private val inbox = Channel<Input>(Channel.UNLIMITED)
    private val mutableState = MutableStateFlow(LiveVoiceState())
    private var started = false

    /** What the call is doing now. */
    val state: StateFlow<LiveVoiceState> = mutableState.asStateFlow()
    private val mutableContextUnavailable = MutableStateFlow(false)
    internal val contextUnavailable: StateFlow<Boolean> = mutableContextUnavailable.asStateFlow()

    /** Barge-in by the person (the voice button): stops playback now and cancels the response in progress. Safe from any thread. */
    fun interrupt() {
        inbox.trySend(Input.Interrupt)
    }

    /** Cancels the host's automatic end proposal. Safe from any thread; does nothing when none is pending. */
    fun cancelAutoEnd() {
        inbox.trySend(Input.CancelAutoEnd)
    }

    /** Ends the call; [run] returns [LiveVoiceOutcome.Ended]. Safe from any thread. */
    fun end() {
        inbox.trySend(Input.End)
    }

    /** Ends the current manual microphone turn. */
    fun commitAudio() {
        inbox.trySend(Input.CommitAudio)
    }

    /** Discards the current uncommitted microphone turn. */
    fun clearAudio() {
        inbox.trySend(Input.ClearAudio)
    }

    /**
     * Runs the call until it ends and releases the session, microphone, speaker and codecs, also when
     * the caller is cancelled. May be called once.
     */
    suspend fun run(): LiveVoiceOutcome {
        check(!started) { "A LiveVoiceDriver runs one call" }
        started = true
        val call = try {
            Call()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedFailure: Exception) {
            localFailure("construction", expectedFailure)
            // No codec on this device (unsupported, too old an API level, an unsupported rate): the call cannot start.
            withContext(NonCancellable) { withTimeoutOrNull(config.closeTimeout) { session.close() } }
            publish(LiveVoicePhase.ENDED)
            return LiveVoiceOutcome.Failed(VoiceErrorCode.UNAVAILABLE)
        }
        try {
            val outcome = coroutineScope { call.react(this) }
            publish(LiveVoicePhase.ENDED)
            return outcome
        } finally {
            withContext(NonCancellable) { call.release() }
        }
    }

    private fun publish(phase: LiveVoicePhase) = mutableState.update { it.copy(phase = phase) }

    /** Traces where a local step failed and the exception class, never its message. */
    private fun localFailure(stage: String, failure: Exception) {
        val kind = failure::class.simpleName ?: "anonymous"
        runCatching { trace(LiveVoiceTiming(LiveVoiceMark.LOCAL_FAILURE, null, 0L, code = "$stage:$kind")) }
    }

    /** A session failure keeps a typed voice code when it carries one; anything else means the link is gone. */
    private fun transportCode(failure: Exception): VoiceErrorCode =
        (failure as? VoiceAudioException)?.code ?: VoiceErrorCode.UNREACHABLE

    /** All of one call's mutable state, touched only by the reactor except where noted. */
    private inner class Call {
        private val commands = Channel<LiveVoiceCommand>(Channel.UNLIMITED) // overflow: see inbox
        private val ledger = PlaybackLedger()
        private val timings = LiveVoiceTimings(clock, trace)
        private val playback = PlaybackSide()
        private val format = PcmFormat(config.sampleRateHz, 1)
        private val microphone = LiveMicrophone(
            capture, CaptureFormat(format, config.blockSamples),
            CaptureEncoding({ codec.newEncoder(config.sampleRateHz, config.frameMs) }, codecDispatcher),
            CaptureSink(
                muted = { microphoneMuted.value },
                onLevel = { level -> mutableState.update { it.copy(inputLevel = if (microphoneMuted.value) 0f else level) } },
                send = { commands.trySend(LiveVoiceCommand.AppendAudio(it)) },
                onFailed = { code, failure ->
                    failure?.let { localFailure("capture.${code.name}", it) }
                    inbox.trySend(Input.Failed(code))
                },
            ),
        )
        private var decoder: OpusDecoder? = null
        private var decoderItem: LiveVoiceItemId? = null
        private val completedAudio = mutableSetOf<LiveVoiceItemId>()
        private var output: LiveOutput? = null
        private var ready = false
        private var userSpeaking = false
        private var thinking = false
        private var responseActive = false
        private var transportDown = false
        private var cancelledResponse = false
        private var captionItem: LiveVoiceItemId? = null
        private var currentItem: LiveVoiceItemId? = null
        private var silenced: Set<LiveVoiceItemId> = emptySet()
        private var discardUntil = 0L
        private var hostEnded = false
        // Set by the sender once End reached the session; read by release after the sender has completed.
        private var endSent = false
        private var outcome: LiveVoiceOutcome? = null
        private var sender: Job? = null

        /** Whether the host can still be told anything: it has not ended the call and the transport is up. */
        private val hostReachable: Boolean get() = !hostEnded && !transportDown

        suspend fun react(scope: CoroutineScope): LiveVoiceOutcome {
            output = LiveOutput(
                scope, player, format,
                onLevel = { level: AudioLevel -> mutableState.update { it.copy(outputLevel = level.value) } },
                onRendered = { epoch -> inbox.trySend(Input.Rendered(epoch)) },
                onFailed = { epoch -> inbox.trySend(Input.PlayerFailed(epoch)) },
            )
            sender = scope.launch { send() }
            scope.launch { receive() }
            commands.trySend(LiveVoiceCommand.SessionUpdate)
            for (input in inbox) {
                handle(input, scope)
                if (outcome != null) break
            }
            val result = wrapUp(checkNotNull(outcome))
            scope.coroutineContext[Job]?.cancelChildren()
            return result
        }

        /**
         * Settles remaining drops locally on teardown; a dead or ended peer cannot receive them. An End
         * the sender did not deliver (it was cancelled, or stuck behind audio past the close timeout)
         * is sent here, before the session closes.
         */
        suspend fun release() {
            playback.settleLocally()
            decoder?.close()
            microphone.close()
            if (hostReachable && !endSent) {
                withTimeoutOrNull(config.closeTimeout) { runCatching { session.send(LiveVoiceCommand.End) } }
            }
            withTimeoutOrNull(config.closeTimeout) { session.close() }
        }

        /**
         * A normal or failed end tells the host and lets the commands already queued reach it first;
         * returns the call's outcome, which is a failure when the last turn's audio could not be ended.
         */
        private suspend fun wrapUp(result: LiveVoiceOutcome): LiveVoiceOutcome {
            microphone.stop()
            // Once the host ends or the transport fails, only the local ledger can be settled.
            val final = if (hostReachable) playback.endWithHost(result) else result.also { playback.settleLocally() }
            commands.close()
            if (!transportDown) withTimeoutOrNull(config.closeTimeout) { sender?.join() }
            return final
        }

        private suspend fun send() {
            try {
                for (command in commands) {
                    session.send(command)
                    if (command === LiveVoiceCommand.End) endSent = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (expectedFailure: Exception) {
                inbox.trySend(Input.Failed(transportCode(expectedFailure), transportDown = true))
            }
        }

        private suspend fun receive() {
            try {
                session.events.collect { inbox.trySend(Input.Host(it)) }
                inbox.trySend(Input.Failed(VoiceErrorCode.UNREACHABLE, transportDown = true))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (expectedFailure: Exception) {
                inbox.trySend(Input.Failed(transportCode(expectedFailure), transportDown = true))
            }
        }

        private suspend fun handle(input: Input, scope: CoroutineScope) {
            when (input) {
                is Input.Host -> playback.onHost(input.event, scope)
                is Input.Rendered, is Input.PlayerFailed, is Input.Failed -> playback.onDevice(input)
                else -> onPress(input, scope)
            }
            if (outcome == null) playback.publishPhase()
        }

        /** The person's presses. */
        private suspend fun onPress(input: Input, scope: CoroutineScope) {
            when (input) {
                Input.Interrupt -> settle(send = true)
                Input.CancelAutoEnd -> playback.cancelAutoEnd()
                Input.End -> outcome = LiveVoiceOutcome.Ended(byHost = false)
                Input.CommitAudio -> commitAudio(scope)
                Input.ClearAudio -> clearAudio(scope)
                else -> Unit
            }
        }

        /** The session opens, and the host hears the person start and stop. */
        private suspend fun onTurn(event: LiveVoiceEvent, scope: CoroutineScope) {
            when (event) {
                LiveVoiceEvent.Ready -> if (!ready) {
                    ready = true
                    microphone.start(scope)
                }
                LiveVoiceEvent.SpeechStarted -> {
                    userSpeaking = true
                    thinking = false
                    mutableState.update { it.copy(transcript = null, awaitingTranscript = true, caption = null) }
                    settle(send = true)
                }
                LiveVoiceEvent.SpeechStopped -> {
                    userSpeaking = false
                    cancelledResponse = false
                    thinking = true
                    timings.speechStopped()
                }
                else -> Unit
            }
        }

        /** The host's answer: its audio, its text, its end, and ranges it discards. */
        private suspend fun onResponse(event: LiveVoiceEvent) {
            when (event) {
                is LiveVoiceEvent.AudioDelta -> playback.onAudio(event)
                is LiveVoiceEvent.AudioDone -> playback.onAudioDone(event.itemId)
                is LiveVoiceEvent.TextDelta -> onText(event)
                // A finished turn's words: the person's become the transcript, the agent's (as heard) the caption.
                is LiveVoiceEvent.ItemDone -> finalWords.onItemDone(event)
                LiveVoiceEvent.ResponseDone -> playback.onResponseDone()
                is LiveVoiceEvent.Flush -> {
                    discardUntil = maxOf(discardUntil, event.range.end.value)
                    settle(send = false)
                }
                else -> Unit
            }
        }

        /** The host proposes ending the call, or ends it. */
        private fun onCallControl(event: LiveVoiceEvent) {
            fun hostFinished(result: LiveVoiceOutcome) {
                hostEnded = true
                outcome = result
            }
            when (event) {
                LiveVoiceContextUnavailable -> mutableContextUnavailable.value = true
                LiveVoiceEvent.AutoEndProposed -> mutableState.update { it.copy(autoEndProposed = true) }
                LiveVoiceEvent.Busy -> hostFinished(LiveVoiceOutcome.Busy)
                is LiveVoiceEvent.Error -> hostFinished(LiveVoiceOutcome.Failed(event.code))
                LiveVoiceEvent.Ended -> hostFinished(LiveVoiceOutcome.Ended(byHost = true))
                else -> Unit
            }
        }

        /** Ends the turn keeping everything captured; an encoder that cannot end its stream fails the call. */
        private suspend fun commitAudio(scope: CoroutineScope) {
            if (!ready) return
            val failed = microphone.finish() ?: run {
                commands.trySend(LiveVoiceCommand.CommitAudio)
                microphone.restart(scope)
            }
            failed?.let { code -> outcome = LiveVoiceOutcome.Failed(code) }
        }

        /** Ends the turn discarding it: what was captured short of a block and the encoder's tail are dropped. */
        private suspend fun clearAudio(scope: CoroutineScope) {
            if (!ready) return
            microphone.stop()
            commands.trySend(LiveVoiceCommand.ClearAudio)
            microphone.restart(scope)?.let { code -> outcome = LiveVoiceOutcome.Failed(code) }
        }

        private fun onText(event: LiveVoiceEvent.TextDelta) {
            if (cancelledResponse || event.itemId in silenced) return
            thinking = false
            responseActive = true
            currentItem = event.itemId
            val append = captionItem == event.itemId
            captionItem = event.itemId
            mutableState.update {
                val prefix = if (append) it.caption?.value.orEmpty() else ""
                it.copy(caption = VoiceText(prefix + event.text))
            }
        }

        /**
         * Stops playback and settles the books: every accepted sample is reported played or dropped.
         * With [send] (a barge-in) the response in progress is cancelled and each item cut short is
         * truncated at its last rendered sample; without it (a host flush, the end of the call) only
         * the ranges are reported.
         */
        private suspend fun settle(send: Boolean) {
            output?.stop()?.let { ledger.render(it) }
            val cancelling = send && responseActive
            val resolved = ledger.interrupt(currentItem.takeIf { cancelling })
            if (cancelling) commands.trySend(LiveVoiceCommand.CancelResponse)
            playback.account(resolved, truncate = send)
            if (cancelling) {
                responseActive = false
                cancelledResponse = true
            }
            mutableState.update { it.copy(outputLevel = 0f) }
        }

        private val finalWords = FinalWords()

        /** The person's words as they are recognised, then each finished turn's words: theirs and the agent's as heard. */
        private inner class FinalWords {
            private var partialItem: LiveVoiceItemId? = null
            private var partial = ""
            private val finishedUsers = mutableSetOf<LiveVoiceItemId>()

            /** More of the words of the person's turn in progress; a turn already final keeps its final words. */
            fun onUserWords(event: LiveVoiceEvent.UserWordsDelta) {
                if (event.itemId in finishedUsers) return
                if (partialItem != event.itemId) {
                    partialItem = event.itemId
                    partial = ""
                }
                partial += event.text.value
                val words = VoiceText(partial).takeUnless { it.isBlank } ?: return
                mutableState.update { it.copy(transcript = words, awaitingTranscript = false) }
            }

            fun onItemDone(event: LiveVoiceEvent.ItemDone) {
                val text = event.text?.takeUnless { it.isBlank }
                if (event.role == LiveVoiceRole.USER) {
                    finishedUsers += event.itemId
                    if (partialItem == event.itemId) partialItem = null
                    mutableState.update { it.copy(transcript = text, awaitingTranscript = false) }
                    return
                }
                if (text == null) return
                val playable = !cancelledResponse && event.itemId !in silenced
                if (captionItem != event.itemId && !playable) return
                captionItem = event.itemId
                mutableState.update { it.withFinishedWords(event) }
            }
        }

        private inner class PlaybackSide {
            suspend fun endWithHost(result: LiveVoiceOutcome): LiveVoiceOutcome {
                decoderItem?.let { activeItem ->
                    silenced = silenced + activeItem
                    finishDecoder()
                }
                val final = if (ready && result is LiveVoiceOutcome.Ended) {
                    microphone.finish()?.let { LiveVoiceOutcome.Failed(it) } ?: result
                } else {
                    result
                }
                settle(send = false)
                commands.trySend(LiveVoiceCommand.End)
                return final
            }

            suspend fun onHost(event: LiveVoiceEvent, scope: CoroutineScope) {
                when (event) {
                    LiveVoiceEvent.Ready, LiveVoiceEvent.SpeechStarted, LiveVoiceEvent.SpeechStopped -> onTurn(event, scope)
                    is LiveVoiceEvent.AudioDelta, is LiveVoiceEvent.AudioDone, is LiveVoiceEvent.TextDelta,
                    LiveVoiceEvent.ResponseDone, is LiveVoiceEvent.Flush, is LiveVoiceEvent.ItemDone,
                    -> onResponse(event)
                    is LiveVoiceEvent.UserWordsDelta -> finalWords.onUserWords(event)
                    else -> onCallControl(event)
                }
            }

            suspend fun onDevice(input: Input) {
                val currentEpoch = output?.current?.epoch
                when (input) {
                    is Input.Rendered -> if (input.epoch == currentEpoch) onRendered()
                    is Input.PlayerFailed -> if (input.epoch == currentEpoch) {
                        outcome = LiveVoiceOutcome.Failed(VoiceErrorCode.PLAYBACK_FAILED)
                    }
                    is Input.Failed -> {
                        transportDown = input.transportDown
                        outcome = LiveVoiceOutcome.Failed(input.code)
                    }
                    else -> Unit
                }
            }

            fun publishPhase() {
                val phase = when {
                    !ready -> LiveVoicePhase.CONNECTING
                    userSpeaking -> LiveVoicePhase.HEARING
                    ledger.unrendered > 0 -> LiveVoicePhase.SPEAKING
                    thinking || responseActive -> LiveVoicePhase.THINKING
                    else -> LiveVoicePhase.LISTENING
                }
                if (ledger.unrendered == 0L) timings.drained(ledger.rendered)
                publish(phase)
            }

            fun cancelAutoEnd() {
                if (!mutableState.value.autoEndProposed) return
                commands.trySend(LiveVoiceCommand.CancelAutoEnd)
                mutableState.update { it.copy(autoEndProposed = false) }
            }

            suspend fun onResponseDone() {
                decoderItem?.let { onAudioDone(it) }
                if (outcome != null) return
                cancelledResponse = false
                responseActive = false
                thinking = false
                if (ledger.unrendered == 0L) currentItem = null
            }

            /** Reports the played and dropped ranges and, with [truncate] (a barge-in), cuts each item short. */
            fun account(resolved: LedgerInterruption, truncate: Boolean) {
                val report = ledger.report(resolved.played, resolved.dropped)
                if (resolved.played.isNotEmpty() || resolved.dropped.isNotEmpty()) commands.trySend(report)
                if (!truncate) return
                resolved.cuts.forEach { cut ->
                    val lost = report.progress.firstOrNull { it.item == cut.item }?.dropped.orEmpty()
                        .sumOf { it.end.value - it.start.value }
                    timings.interrupted(cut.item, cut.position.value, lost)
                    commands.trySend(LiveVoiceCommand.Truncate(cut.item, cut.position))
                }
                silenced = silenced + resolved.cuts.map { it.item }
            }

            /** Stops playback and settles the books locally only: the host cannot receive the report. */
            suspend fun settleLocally() {
                output?.stop()?.let { ledger.render(it) }
                ledger.interrupt()
            }

            suspend fun onRendered() {
                output?.current?.let { ledger.render(it.rendered) }
                timings.rendered(currentItem, ledger.rendered)
                val batchFull = ledger.unreported >= config.reportEverySamples
                val drainedWithUnreported = ledger.unrendered == 0L && ledger.unreported > 0
                if (batchFull || drainedWithUnreported) {
                    commands.trySend(ledger.report(ledger.takePlayed(), emptyList()))
                }
            }

            suspend fun onAudioDone(item: LiveVoiceItemId) {
                if (!completedAudio.add(item)) return
                if (decoderItem != item) return
                try {
                    finishDecoder()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (expectedFailure: Exception) {
                    outcome = LiveVoiceOutcome.Failed(VoiceErrorCode.BAD_RESPONSE)
                }
            }

            suspend fun onAudio(event: LiveVoiceEvent.AudioDelta) {
                if (!ready) {
                    outcome = LiveVoiceOutcome.Failed(VoiceErrorCode.BAD_RESPONSE)
                    return
                }
                if (event.itemId in completedAudio) return
                val pcm = try {
                    if (decoderItem != null && decoderItem != event.itemId) {
                        outcome = LiveVoiceOutcome.Failed(VoiceErrorCode.BAD_RESPONSE)
                        return
                    }
                    withContext(codecDispatcher) { decoderFor(event.itemId).decode(event.audio) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (expectedFailure: Exception) {
                    outcome = LiveVoiceOutcome.Failed(VoiceErrorCode.BAD_RESPONSE)
                    return
                }
                if (pcm.isNotEmpty()) timings.delta(event.itemId, pcm.size)
                acceptPcm(event.itemId, pcm)
            }

            private fun acceptPcm(item: LiveVoiceItemId, pcm: ShortArray) {
                if (pcm.isEmpty()) {
                    // Audio of [item] arrived but decoded to nothing yet (an Ogg page split before its first
                    // packet): its response is still being produced, so a barge-in must cancel it.
                    if (cancelledResponse || item in silenced) return
                    responseActive = true
                    currentItem = item
                    return
                }
                // Audio of a cancelled or truncated response, or inside a flushed range, is counted and dropped.
                val refused = refusedSamples(pcm.size, cancelledResponse || item in silenced, discardUntil - ledger.streamEnd)
                if (refused > 0) commands.trySend(ledger.report(emptyList(), listOf(ledger.skip(item, refused))))
                if (refused == pcm.size) return
                thinking = false
                responseActive = true
                currentItem = item
                val kept = if (refused == 0) pcm else pcm.copyOfRange(refused, pcm.size)
                ledger.accept(item, kept.size)
                output?.write(kept)
            }

            suspend fun finishDecoder() {
                val active = decoder ?: return
                val item = checkNotNull(decoderItem)
                val tail = withContext(codecDispatcher) { active.finish() }
                active.close()
                decoder = null
                decoderItem = null
                acceptPcm(item, tail)
            }

            /** Each item is its own Ogg/Opus stream, so a new item gets a new decoder. */
            private fun decoderFor(item: LiveVoiceItemId): OpusDecoder {
                decoder?.takeIf { decoderItem == item }?.let { return it }
                decoderItem = item
                return codec.newDecoder(config.sampleRateHz).also { decoder = it }
            }

        }

    }
}

/**
 * How many of [size] decoded samples to drop: all of them when the item is [silenced] (its response
 * was cancelled or truncated), else those still inside a flushed range ending [flushedAhead] samples
 * past the stream end.
 */
private fun refusedSamples(size: Int, silenced: Boolean, flushedAhead: Long): Int =
    if (silenced) size else minOf(size.toLong(), maxOf(0L, flushedAhead)).toInt()
