package com.letta.mobile.data.voice.alba.handsfree.driver

import com.letta.mobile.data.voice.alba.handsfree.AlbaWakePhrase
import com.letta.mobile.data.voice.alba.handsfree.AlbaWakePhrases
import com.letta.mobile.data.voice.alba.handsfree.HandsFreeAudio
import com.letta.mobile.data.voice.alba.handsfree.HandsFreeMode
import com.letta.mobile.data.voice.alba.handsfree.input.HandsFreeInput
import com.letta.mobile.data.voice.alba.handsfree.machine.HandsFreeModel
import com.letta.mobile.data.voice.alba.wire.AlbaWire
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.pcm.StreamingResampler
import com.letta.mobile.data.voice.wake.WakeWordSession
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The microphone side of the driver: it collects the frame source for as long as hands-free is
 * armed, keeps the [MicTape], feeds the wake engine (only while armed and not suppressed by Alba's own
 * sound, R5), measures loudness and time from the frames themselves and turns each frame into a
 * [HandsFreeInput.Mic]. It also delivers each live-call frame to [onCallAudio] (24 kHz) and keeps
 * the speech spoken while triage and call setup run, so no words are lost.
 */
internal class MicPump(
    private val scope: CoroutineScope,
    private val audio: HandsFreeAudio,
    private val sound: Sound,
    private val model: () -> HandsFreeModel,
    private val dispatch: (HandsFreeInput) -> Unit,
    private val onCallAudio: suspend (ShortArray) -> Unit,
) {
    private val lock = SynchronizedObject()
    private val micRate = audio.microphone.format.sampleRateHz
    private val frameMs = audio.microphone.format.frameSamples * MS_PER_SECOND / micRate
    private val upsampler = { StreamingResampler(PcmFormat(micRate, 1), PcmFormat(AlbaWire.SAMPLE_RATE_HZ, 1)) }
    private var wake: WakeWordSession? = null
    private var wakePhrase: AlbaWakePhrase? = null
    private var job: Job? = null
    private var clockMs = 0L
    private var wasPlaying = false
    private var playEndedAtMs = Long.MIN_VALUE / 2
    private var quietWaitMs = -1
    private var wakeCooldownMs = 0
    private var live: StreamingResampler? = null
    private var postCap = ArrayDeque<ShortArray>()
    private var postCapMs = 0

    /** The recent audio and the capture in progress. */
    val tape = MicTape(micRate)

    /** Starts collecting frames; [needWake] opens the wake engine for [phrase] first. Reports the outcome as an input. */
    fun open(needWake: Boolean, phrase: AlbaWakePhrase) {
        if (job?.isActive == true) {
            dispatch(HandsFreeInput.AudioReady)
            return
        }
        job = scope.launch {
            if (needWake && !openWake(phrase)) {
                dispatch(HandsFreeInput.AudioFailed)
                return@launch
            }
            dispatch(HandsFreeInput.AudioReady)
            collect()
        }
    }

    /** Stops collecting, closes the wake engine and clears the tape. */
    fun close() {
        job?.cancel()
        job = null
        tape.clear()
        synchronized(lock) {
            wake?.close()
            wake = null
            wakePhrase = null
            live = null
            quietWaitMs = -1
            postCap.clear()
            postCapMs = 0
        }
    }

    /** Forgets the wake engine's buffered audio. */
    fun resetWake() {
        synchronized(lock) { wake?.reset() }
    }

    /** Switches to the wake [phrase] without restarting the microphone. */
    fun changePhrase(phrase: AlbaWakePhrase) {
        if (wake == null || wakePhrase == phrase) return
        scope.launch { openWake(phrase) }
    }

    /** Waits (counted in frames) for Alba's sound to die away, then reports quiet. Immediate with no microphone. */
    fun awaitQuiet() {
        if (job?.isActive != true) {
            dispatch(HandsFreeInput.Quiet)
            return
        }
        synchronized(lock) { quietWaitMs = 0 }
    }

    /** Starts feeding live-call audio from the next frame; speech heard since triage is sent first. */
    suspend fun startCallAudio() {
        val backlog = synchronized(lock) {
            live = upsampler()
            val parts = postCap.toList()
            postCap.clear()
            postCapMs = 0
            parts
        }
        val converter = synchronized(lock) { live } ?: return
        backlog.forEach { onCallAudio(converter.process(it)) }
    }

    /** Stops feeding live-call audio. */
    fun stopCallAudio() {
        synchronized(lock) { live = null }
    }

    /** Starts keeping the speech heard while triage and call setup run (up to 12 s). */
    fun keepPostCapture() {
        synchronized(lock) {
            postCap.clear()
            postCapMs = 0
        }
    }

    private suspend fun openWake(phrase: AlbaWakePhrase): Boolean {
        val opened = audio.openWake(phrase) ?: return false
        synchronized(lock) {
            wake?.close()
            wake = opened
            wakePhrase = phrase
        }
        return true
    }

    private suspend fun collect() {
        try {
            audio.microphone.frames().collect { frame -> onFrame(frame) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            dispatch(HandsFreeInput.AudioFailed)
        }
    }

    private suspend fun onFrame(frame: AudioFrame) {
        val samples = frame.samples
        val now = model()
        clockMs += frameMs
        val playing = sound.isPlaying()
        if (wasPlaying && !playing) playEndedAtMs = clockMs
        wasPlaying = playing
        val quietFor = if (playing) 0 else (clockMs - playEndedAtMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        tape.append(samples)
        if (now.mode == HandsFreeMode.TRIAGING || now.mode == HandsFreeMode.CONNECTING) keep(samples)
        if (now.mode == HandsFreeMode.ARMED && !now.wakeSuppressed && !playing && quietFor >= WAKE_TAIL_MS) feedWake(frame, now)
        wakeCooldownMs = (wakeCooldownMs - frameMs).coerceAtLeast(0)
        dispatch(
            HandsFreeInput.Mic(
                level = levelOf(samples), ms = frameMs, playing = playing, quietForMs = quietFor,
                albaTalking = sound.callTalking(), albaAudible = sound.callAudible(),
            ),
        )
        if (now.mode == HandsFreeMode.LIVE) synchronized(lock) { live }?.let { onCallAudio(it.process(samples)) }
        checkQuiet(playing, quietFor)
    }

    private fun feedWake(frame: AudioFrame, now: HandsFreeModel) {
        val session = synchronized(lock) { wake } ?: return
        val hit = session.process(frame) ?: return
        if (wakeCooldownMs > 0 || hit.confidence.value < now.settings.threshold) return
        wakeCooldownMs = WAKE_COOLDOWN_MS
        dispatch(HandsFreeInput.WakeDetected)
    }

    private fun keep(samples: ShortArray) {
        synchronized(lock) {
            if (postCapMs >= MAX_POST_CAPTURE_MS) return
            postCap.addLast(samples.copyOf())
            postCapMs += frameMs
        }
    }

    private fun checkQuiet(playing: Boolean, quietFor: Int) {
        val waited = synchronized(lock) {
            if (quietWaitMs < 0) return
            quietWaitMs += frameMs
            quietWaitMs
        }
        if ((!playing && quietFor >= QUIET_TAIL_MS) || waited >= QUIET_GIVE_UP_MS) {
            synchronized(lock) { quietWaitMs = -1 }
            dispatch(HandsFreeInput.Quiet)
        }
    }

    private companion object {
        const val MS_PER_SECOND = 1000
        const val WAKE_TAIL_MS = 400
        const val WAKE_COOLDOWN_MS = 2_000
        const val QUIET_TAIL_MS = 500
        const val QUIET_GIVE_UP_MS = 15_000
        const val MAX_POST_CAPTURE_MS = 12_000
    }

    /** The wake phrase [id] settings name, or the default. */
    fun phraseOf(settings: com.letta.mobile.data.voice.alba.handsfree.AlbaHandsFreeSettings): AlbaWakePhrase =
        AlbaWakePhrases.find(settings.wakePhrase) ?: AlbaWakePhrases.all.first()
}
