package com.letta.mobile.data.voice.alba.handsfree

import com.letta.mobile.data.voice.alba.AlbaFallback
import com.letta.mobile.data.voice.alba.client.AlbaException
import com.letta.mobile.data.voice.alba.client.AlbaSidecar
import com.letta.mobile.data.voice.alba.handsfree.driver.DirectAnswer
import com.letta.mobile.data.voice.alba.handsfree.driver.MicPump
import com.letta.mobile.data.voice.alba.handsfree.driver.MicTape
import com.letta.mobile.data.voice.alba.handsfree.driver.Sound
import com.letta.mobile.data.voice.alba.handsfree.driver.meterLevel
import com.letta.mobile.data.voice.alba.handsfree.effect.HandsFreeEffect
import com.letta.mobile.data.voice.alba.handsfree.effect.SelectWhy
import com.letta.mobile.data.voice.alba.handsfree.input.HandsFreeInput
import com.letta.mobile.data.voice.alba.handsfree.machine.HandsFreeMachine
import com.letta.mobile.data.voice.alba.handsfree.machine.HandsFreeModel
import com.letta.mobile.data.voice.alba.lease.DeviceLease
import com.letta.mobile.data.voice.alba.lease.SelectOutcome
import com.letta.mobile.data.voice.alba.live.AlbaCallSession
import com.letta.mobile.data.voice.alba.live.CallEvent
import com.letta.mobile.data.voice.alba.live.CallPhase
import com.letta.mobile.data.voice.alba.live.CallRequest
import com.letta.mobile.data.voice.alba.live.DelegateBridge
import com.letta.mobile.data.voice.alba.live.SeedMode
import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.TriageResponse
import com.letta.mobile.data.voice.alba.wire.TriageRid
import com.letta.mobile.data.voice.alba.wire.TriageSeed
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Runs hands-free Alba: the pure [HandsFreeMachine] plus the effects it asks for, wired to the
 * voice module's ports (microphone frames, wake session, player) and to the sidecar, the device lease
 * and the live call. Inputs from any thread are queued and reduced one at a time; effects run on
 * [scope]. The screen reads [state], reacts to [fallbacks] (leave Alba for the cascade, R2) and may
 * show [callEvents] (captions, helper chips) during a call.
 *
 * Controls: [arm]/[disarm] (hands-free on/off), [tapToAsk], [talkLive], [endNow], [keepTalking].
 */
class HandsFreeDriver(
    private val scope: CoroutineScope,
    private val sidecar: AlbaSidecar,
    /** This install's device id. */
    val device: AlbaDeviceId,
    private val audio: HandsFreeAudio,
    private val call: CallPorts,
    private val options: HandsFreeOptions = HandsFreeOptions(),
) {
    private val lock = SynchronizedObject()
    private val queue = ArrayDeque<HandsFreeInput>()
    private var draining = false
    private var model = HandsFreeModel.initial(options.settings, ridPrefix(options))
    private val mutableState = MutableStateFlow(model.view)
    private val mutableFallbacks = MutableSharedFlow<AlbaFallback>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val mutableCallEvents = MutableSharedFlow<CallEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val sound = Sound()
    private val lease = DeviceLease(sidecar, device, scope, options.leaseCadence) { reason -> dispatch(HandsFreeInput.LeaseLost(reason)) }
    private val pump = MicPump(scope, audio, sound, { synchronized(lock) { model } }, ::dispatch) { pcm -> session?.sendMic(pcm) }
    private var session: AlbaCallSession? = null
    private var callJobs: Job? = null
    private var directJob: Job? = null
    private var seedPcm: ShortArray? = null
    private var lastExchange: String? = null

    /** What the screen draws. */
    val state: StateFlow<HandsFreeState> = mutableState.asStateFlow()

    /** Leave Alba for the cascade voice mode (R2); the driver has already released everything. */
    val fallbacks: SharedFlow<AlbaFallback> = mutableFallbacks.asSharedFlow()

    /** Captions, helper chips and mic-gate changes of the live call. */
    val callEvents: SharedFlow<CallEvent> = mutableCallEvents.asSharedFlow()

    /** Turns hands-free on: the microphone and wake word start and this device becomes the active one. */
    fun arm() = dispatch(HandsFreeInput.Arm)

    /** Turns hands-free off: the lease is released and the microphone and wake word are closed. */
    fun disarm() = dispatch(HandsFreeInput.Disarm)

    /** "Tap to ask": behaves like a wake without the phrase; [takeover] makes this the active device. */
    fun tapToAsk(takeover: Boolean = true) = dispatch(HandsFreeInput.TapToAsk(takeover))

    /** "Talk live": straight into a call. */
    fun talkLive() = dispatch(HandsFreeInput.TalkLive)

    /** Ends or cancels whatever is going on. */
    fun endNow() = dispatch(HandsFreeInput.EndNow)

    /** Keeps a call going during the "ending, tap to keep talking" window. */
    fun keepTalking() = dispatch(HandsFreeInput.KeepTalking)

    /** Applies new tuning live; a changed wake phrase takes effect without restarting the microphone. */
    fun updateSettings(settings: AlbaHandsFreeSettings) {
        dispatch(HandsFreeInput.SettingsChanged(settings))
        if (model.view.handsFree) pump.changePhrase(pump.phraseOf(settings.validated()))
    }

    private fun dispatch(input: HandsFreeInput) {
        synchronized(lock) {
            queue.addLast(input)
            if (draining) return
            draining = true
        }
        while (true) {
            val next = synchronized(lock) {
                queue.removeFirstOrNull() ?: run { draining = false; null }
            } ?: return
            step(next)
        }
    }

    private fun step(input: HandsFreeInput) {
        val result = synchronized(lock) {
            val reduced = HandsFreeMachine.reduce(model, input)
            model = reduced.model
            reduced
        }
        if (mutableState.value != result.model.view) mutableState.value = result.model.view
        lease.setInTurn(result.model.mode !in RESTING)
        result.effects.forEach(::run)
    }

    private fun run(effect: HandsFreeEffect) {
        when (effect) {
            is HandsFreeEffect.OpenAudio -> pump.open(effect.needWake, pump.phraseOf(model.settings))
            HandsFreeEffect.CloseAudio -> pump.close()
            HandsFreeEffect.ResetWake -> pump.resetWake()
            is HandsFreeEffect.Select -> select(effect.why)
            HandsFreeEffect.ClaimTurn -> scope.launch { dispatch(HandsFreeInput.TurnDone(lease.turn())) }
            HandsFreeEffect.ReleaseLease -> scope.launch { lease.release() }
            is HandsFreeEffect.StartCapture -> startCapture(effect)
            is HandsFreeEffect.SendPartial -> sendPartial(effect)
            HandsFreeEffect.DiscardCapture -> pump.tape.discardCapture()
            is HandsFreeEffect.Triage -> triage(effect)
            is HandsFreeEffect.RunDirect -> runDirect(effect.response)
            is HandsFreeEffect.StartCall -> startCall(effect)
            is HandsFreeEffect.EndCall -> endCall()
            HandsFreeEffect.AbortDirect, HandsFreeEffect.StopTts -> abortDirect()
            is HandsFreeEffect.Chime -> if (model.settings.chime) scope.launch { options.chime.play(effect.tone) }
            HandsFreeEffect.AwaitQuiet -> pump.awaitQuiet()
            is HandsFreeEffect.ClassifyUtterance -> classify(effect)
            is HandsFreeEffect.ReportAutoEnd -> reportAutoEnd(effect)
            is HandsFreeEffect.Fallback -> mutableFallbacks.tryEmit(AlbaFallback(effect.reason))
        }
    }

    private fun select(why: SelectWhy) {
        scope.launch {
            val outcome = lease.select()
            val epoch = lease.epoch.takeIf { outcome == SelectOutcome.GRANTED }
            dispatch(HandsFreeInput.SelectDone(epoch, reachable = outcome != SelectOutcome.UNREACHABLE))
        }
    }

    private fun startCapture(effect: HandsFreeEffect.StartCapture) {
        pump.tape.startCapture(effect.prerollMs)
    }

    private fun sendPartial(effect: HandsFreeEffect.SendPartial) {
        val epoch = lease.epoch ?: return
        val bytes = pump.tape.takePartial()
        if (bytes.isEmpty()) return
        scope.launch {
            try {
                sidecar.partial(effect.rid, device, epoch, bytes, effect.pause)
            } catch (error: CancellationException) {
                throw error
            } catch (error: AlbaException) {
                // Speculation is an optimisation; a lost partial only costs the head start.
            }
        }
    }

    private fun triage(effect: HandsFreeEffect.Triage) {
        val captured = pump.tape.finishCapture(effect.trimSilenceMs)
        seedPcm = captured
        pump.keepPostCapture()
        if (captured == null) {
            dispatch(HandsFreeInput.TriageFailed(com.letta.mobile.data.voice.alba.client.AlbaFailure.BAD_RESPONSE))
            return
        }
        val wav = MicTape.wav(captured)
        val context = lastExchange.takeIf { effect.withContext }
        val epoch = lease.epoch
        scope.launch {
            try {
                dispatch(HandsFreeInput.TriageDone(sidecar.triage(effect.rid, device, epoch, wav, context, effect.takeover)))
            } catch (error: CancellationException) {
                throw error
            } catch (error: AlbaException) {
                dispatch(HandsFreeInput.TriageFailed(error.failure))
            }
        }
    }

    private fun runDirect(response: TriageResponse) {
        val answer = DirectAnswer(sidecar, audio.player, options.quickActions, device, { meterLevel(it.value) }, sound::setDirect)
        directJob = scope.launch {
            val outcome = answer.run(response, lease.epoch)
            lastExchange = exchange(response, answer.spoken)
            dispatch(HandsFreeInput.DirectDone(outcome))
        }
    }

    private fun exchange(response: TriageResponse, answer: String?): String? {
        val said = answer?.takeIf { it.isNotBlank() } ?: return null
        val user = response.transcript?.value.orEmpty()
        return "User: $user\nAlba: $said"
    }

    private fun abortDirect() {
        directJob?.cancel()
        directJob = null
        sound.setDirect(false)
    }

    private fun startCall(effect: HandsFreeEffect.StartCall) {
        val epoch = lease.epoch
        if (epoch == null) {
            dispatch(HandsFreeInput.LeaseLost(com.letta.mobile.data.voice.alba.lease.LeaseLossReason.FENCED))
            return
        }
        val request = CallRequest(device, epoch, options.persona.text(), seedMode(effect), delegateToClient = options.delegation != null)
        val playback = com.letta.mobile.data.voice.alba.live.DuplexPlaybackBuffer()
        val opened = AlbaCallSession(
            request, call.connector, call.newDecoder(), call.newEncoder(), scope, playback,
            options.delegation?.let { DelegateBridge(it.responder) },
        )
        session = opened
        sound.setCall(playback)
        callJobs = scope.launch { runCall(opened) }
    }

    private fun seedMode(effect: HandsFreeEffect.StartCall): SeedMode {
        val pcm = seedPcm
        val rid: TriageRid? = effect.rid
        return when {
            effect.seed == TriageSeed.PREFILL && rid != null -> SeedMode.Prefill(rid, pcm)
            effect.seed == TriageSeed.REPLAY && pcm != null -> SeedMode.Replay(pcm)
            else -> SeedMode.None
        }
    }

    private suspend fun runCall(opened: AlbaCallSession) {
        val watchers = scope.launch { watch(opened) }
        val voice = scope.launch {
            try {
                audio.player.play(opened.playbackChunks()) { }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // The call itself reports its ending; a failed speaker only silences it.
            }
        }
        opened.start()
        watchers.join()
        voice.cancel()
    }

    private suspend fun watch(opened: AlbaCallSession) {
        val events = scope.launch { opened.events.collect { onCallEvent(it) } }
        opened.phase.collect { phase ->
            when (phase) {
                CallPhase.Live -> {
                    dispatch(HandsFreeInput.CallConnected)
                    pump.startCallAudio()
                }
                is CallPhase.Ended -> {
                    pump.stopCallAudio()
                    sound.setCall(null)
                    dispatch(HandsFreeInput.CallEnded(phase.end))
                    events.cancel()
                    return@collect
                }
                CallPhase.Idle, CallPhase.Connecting -> Unit
            }
            if (phase is CallPhase.Ended) return@collect
        }
    }

    private fun onCallEvent(event: CallEvent) {
        mutableCallEvents.tryEmit(event)
        when (event) {
            is CallEvent.Text -> dispatch(HandsFreeInput.AlbaSaid(event.text))
            is CallEvent.Helper -> dispatch(HandsFreeInput.HelperPending(pendingHelpers(event)))
            CallEvent.MicOpen -> dispatch(HandsFreeInput.MicGateOpened)
            is CallEvent.Seed, is CallEvent.ServerError -> Unit
        }
    }

    private val open = mutableSetOf<Int>()

    private fun pendingHelpers(event: CallEvent.Helper): Int = synchronized(lock) {
        val id = event.event.id.value
        val working = event.event.what in WORKING
        if (working) open += id else open -= id
        open.size
    }

    private fun endCall() {
        val ending = session
        session = null
        sound.setCall(null)
        pump.stopCallAudio()
        synchronized(lock) { open.clear() }
        scope.launch {
            ending?.end()
            callJobs?.cancel()
        }
    }

    private fun classify(effect: HandsFreeEffect.ClassifyUtterance) {
        val epoch = lease.epoch ?: return
        val pcm = pump.tape.lastAt24k(effect.durationMs)
        scope.launch {
            try {
                val answer = sidecar.liveTurn(device, epoch, MicTape.wav(pcm), effect.assistantLast.value)
                dispatch(HandsFreeInput.UtteranceClassified(effect.seq, answer.ending, answer.question, answer.words))
            } catch (error: CancellationException) {
                throw error
            } catch (error: AlbaException) {
                // A failed classification only means this utterance cannot end the call.
            }
        }
    }

    private fun reportAutoEnd(effect: HandsFreeEffect.ReportAutoEnd) {
        scope.launch {
            try {
                sidecar.autoEnd(com.letta.mobile.data.voice.alba.wire.AutoEndReport(effect.kind.wire, effect.reason, effect.ms))
            } catch (error: CancellationException) {
                throw error
            } catch (error: AlbaException) {
                // Counters only.
            }
        }
    }

    private companion object {
        val RESTING = setOf(HandsFreeMode.OFF, HandsFreeMode.ARMING, HandsFreeMode.ARMED)
        val WORKING = setOf(
            com.letta.mobile.data.voice.alba.frame.HelperWhat.CHECKING,
            com.letta.mobile.data.voice.alba.frame.HelperWhat.READY,
            com.letta.mobile.data.voice.alba.frame.HelperWhat.PAUSED,
            com.letta.mobile.data.voice.alba.frame.HelperWhat.RESUMED,
            com.letta.mobile.data.voice.alba.frame.HelperWhat.ACTION,
        )

        fun ridPrefix(options: HandsFreeOptions): String = options.random.nextLong().toULong().toString(RADIX).takeLast(RID_CHARS)

        const val RADIX = 36
        const val RID_CHARS = 8
    }
}
