package ca.oculair.baken.data.voice.session

import ca.oculair.baken.data.flow.DerivedStateFlow
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceLoopConfig
import ca.oculair.baken.data.voice.VoicePhase
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.activation.VoiceActivationEvent
import ca.oculair.baken.data.voice.activation.VoiceActivationKind
import ca.oculair.baken.data.voice.audio.pcm.VoiceLevelMeter
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrantSource
import ca.oculair.baken.data.voice.host.client.DeviceIntent
import ca.oculair.baken.data.voice.host.client.DeviceOwnership
import ca.oculair.baken.data.voice.host.client.DeviceSession
import ca.oculair.baken.data.voice.host.client.DisplacementFollow
import ca.oculair.baken.data.voice.host.client.deviceIntent
import ca.oculair.baken.data.voice.host.client.SharedVoiceSetup
import ca.oculair.baken.data.voice.host.client.VoiceRoute
import ca.oculair.baken.data.voice.local.LocalHandoverReason
import ca.oculair.baken.data.voice.live.LiveVoiceDriver
import ca.oculair.baken.data.voice.live.call.LiveVoiceCallHandle
import ca.oculair.baken.data.voice.live.call.LiveVoiceCallRequest
import ca.oculair.baken.data.voice.live.call.LiveVoiceCalls
import ca.oculair.baken.data.voice.live.call.LiveVoiceSeed
import ca.oculair.baken.data.voice.live.LiveVoiceOutcome
import ca.oculair.baken.data.voice.live.LiveVoicePhase
import ca.oculair.baken.data.voice.loop.HostDeviceFollow
import ca.oculair.baken.data.voice.loop.VoiceLoop
import ca.oculair.baken.data.voice.loop.VoiceLoopRuntime
import ca.oculair.baken.data.voice.output.VoiceSessionControls
import ca.oculair.baken.data.voice.output.isWokenSilently
import ca.oculair.baken.data.voice.responder.VoiceChatSession
import ca.oculair.baken.data.voice.session.bound.BoundVoiceChatSession
import ca.oculair.baken.data.voice.session.telemetry.VoiceTelemetry
import ca.oculair.baken.data.voice.session.telemetry.VoiceTelemetrySink
import ca.oculair.baken.data.voice.session.telemetry.attr
import ca.oculair.baken.data.voice.session.telemetry.diagnosticKey
import ca.oculair.baken.data.voice.session.goodbye.GoodbyeHangup
import ca.oculair.baken.data.voice.session.words.LiveCallWords
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What a press of the voice button did. */
enum class VoicePress {
    /** Voice mode started listening. */
    STARTED,

    /** Voice mode was on and is stopping. */
    STOPPED,

    /** The reply was being spoken: it stops and voice mode listens again (it stays on). */
    INTERRUPTED,

    /** The setup is incomplete: open the Voice settings. Nothing started. */
    OPEN_SETUP,

    /** The microphone permission is being asked for; voice mode starts if it is granted. */
    ASKED_PERMISSION,

    /** The controller was shut down; nothing happened. */
    IGNORED,
}

/**
 * Voice mode for one chat page: builds and owns one [VoiceLoop] at a time over the platform's audio,
 * the stored endpoint setup and the chat session [sessions] opens, and publishes a small [state] for
 * the chat bar.
 *
 * A press checks the setup first (a gap opens the Voice settings and starts nothing), then the
 * microphone permission (a refusal settles in [VoiceModeState.NeedsMicPermission]), then starts. A
 * press while the reply is being spoken only interrupts it and voice mode listens on;
 * where the microphone is not echo-cancelled (and the person has not asked to interrupt by speaking)
 * that press is the only way to interrupt, since the ear ignores the microphone while the app speaks
 * ([bargeInByVoice]). The microphone and the speaker are released when: [stop] is called (a press
 * while not speaking), the session's conversation changes to another one, or [shutdown] runs (the
 * page leaves, the window closes; hosts also call [stop] when the app goes to the background). A failure keeps the session so [retry] can
 * hand the ear its kept capture; the loop has already closed the microphone by then.
 *
 * A failed utterance (not delivered, unattributed, a failed run, an answer that timed out, a failed
 * segment of speech) does not end voice mode: the loop keeps listening and the state shows the
 * failure ([VoiceModeState.TurnFailed]) until the person says something new. Only the microphone or
 * its permission going away, a missing setup, an engine that ends or will not let go, or a stop end it.
 *
 * Where the connected host shares a speech server ([shared], over the host connection), sessions go
 * through it: whether setup is missing is then decided from the shared setup (and, where the session
 * listens through the server, this device's one-time audio acknowledgement), never from this
 * device's own server, which is used only when the host does not serve the voice-endpoint contract,
 * has no setup, or the person chose this device's own server. A failed read of the shared setup keeps
 * the last one known, so a host setup in force never silently gives way to this device's own.
 *
 * The wake phrase ([VoiceEngineFactory.wakeActivations], opt-in through the stored setup and only where one is supplied) starts voice
 * mode from standby: while no session runs it listens, and an accepted hit presses to start (the
 * setup and the microphone permission are checked as for a press, without ever opening anything
 * to ask); while a session runs the wake listener has handed the microphone to the loop's ear and
 * hears nothing. The loop returns it when the session ends.
 *
 * Commands are applied in order by one coroutine in [runtime]'s scope and dispatcher; [sessions] is
 * opened on the thread that presses (the UI thread), so a host may read its own UI state there.
 * Nothing here logs audio, transcripts, addresses or keys; every `VoiceMode` event is timed on
 * [timeSource] from the session's `mode.started` and goes to [telemetrySink].
 */
class VoiceModeController(
    private val sessions: VoiceChatSessions,
    private val store: VoiceSetupStore,
    private val engines: VoiceEngineFactory,
    private val microphone: MicrophoneAccess,
    private val runtime: VoiceLoopRuntime,
    private val config: VoiceLoopConfig = VoiceLoopConfig(),
    timeSource: TimeSource = TimeSource.Monotonic,
    telemetrySink: VoiceTelemetrySink = VoiceTelemetrySink.None,
    private val shared: SharedVoiceSetup? = null,
) {
    /** How long the loop stays quiet after the farewell it answered to a clear goodbye before voice mode ends. */
    internal var goodbyeGrace: Duration = GOODBYE_GRACE

    private val telemetry = VoiceTelemetry(timeSource, telemetrySink)
    private val routing = SessionRouting(store, engines, shared)
    private val callSupport = CallSupport()

    /**
     * The voice card's controls and what voice mode is saying: the current reply's spoken
     * segments, the current turn and its clock, the microphone switch and read aloud, and the speech
     * speed (stored in the setup). The switches are the person's and are kept across sessions.
     */
    private val startSwitches = store.switches()
    val controls: VoiceSessionControls = VoiceSessionControls(
        timeSource,
        DerivedStateFlow(store.setup.map { it.tuning.speechSpeed }) { store.setup.value.tuning.speechSpeed },
        saveSpeed = store::setSpeechSpeed,
        // Read once for the session's start; the switches themselves are written through the store.
        storedMicrophoneOff = startSwitches.microphoneOff,
        saveMicrophoneOff = store.switches()::microphoneTurned,
        storedReadAloudOff = !startSwitches.readAloud,
        saveReadAloudOff = { muted -> store.switches().readAloudTurned(!muted) },
    )
    // overflow: one consumer applying presses in order; dropping one could lose a stop.
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val mutableState = MutableStateFlow<VoiceModeState>(VoiceModeState.Off)
    private val closing = MutableStateFlow(false)
    private var live: LiveVoice? = null
    private var call: LiveVoiceCallHandle? = null
    private var callSession: BoundVoiceChatSession? = null

    /** The running session's standing with the host's voice device; a displacement the host confirmed for another session is ignored. */
    private val deviceSession = DeviceSession()
    private val processor: Job = runtime.scope.launch(runtime.dispatcher) {
        for (command in commands) {
            apply(command)
            if (command is Command.Close) break
        }
    }

    /** What the chat bar shows. */
    val state: StateFlow<VoiceModeState> = mutableState.asStateFlow()

    private val mutableBargeInByVoice = MutableStateFlow(false)

    /**
     * Whether speaking interrupts the reply in the current (or last) session: false where voice mode
     * runs half-duplex and only a press interrupts. The status strip words its hint from it.
     */
    val bargeInByVoice: StateFlow<Boolean> = mutableBargeInByVoice.asStateFlow()

    private val mutableMicrophoneLevel = MutableStateFlow(0f)

    /**
     * How loud the microphone is right now, smoothed, from 0 (silence or a quiet room) to 1, at
     * most about 30 updates a second; for the voice band's visual. It follows the levels the ear
     * measures on the frames it already analyses, reads 0 while the microphone is closed, and reads
     * 0 at once while a half-duplex ear ignores the microphone during the reply. A number only.
     */
    val microphoneLevel: StateFlow<Float> = mutableMicrophoneLevel.asStateFlow()

    private val mutablePlaybackLevel = MutableStateFlow(0f)

    /**
     * How loud the reply being played is right now, smoothed, from 0 to 1, at most about 30 updates
     * a second: the level of each chunk of audio as it is written to the speaker, 0 between and
     * after replies. A number only.
     */
    val playbackLevel: StateFlow<Float> = mutablePlaybackLevel.asStateFlow()

    private val mutableLiveWords = MutableStateFlow<LiveCallWords?>(null)
    val liveWords: StateFlow<LiveCallWords?> = mutableLiveWords.asStateFlow()
    private val mutableLiveContextUnavailable = MutableStateFlow(false)

    /** This call started without its initial chat context and can still hear and answer. */
    val liveContextUnavailable: StateFlow<Boolean> = mutableLiveContextUnavailable.asStateFlow()

    private val mutablePartialTranscript = MutableStateFlow<VoiceText?>(null)

    /**
     * The words the person is saying right now, as the ear recognises them (ears that recognise as
     * they hear, like the device's own recogniser, report them; others never do); null between
     * turns and once voice mode stops. For display only: they are the person's words, never log them.
     */
    val partialTranscript: StateFlow<VoiceText?> = mutablePartialTranscript.asStateFlow()

    private val mutableHandover = MutableStateFlow<LocalHandoverReason?>(null)

    /**
     * Why listening moved from the device's recogniser to the speech server in the current session,
     * until the session ends; null otherwise. The chat bar tells the person once.
     */
    val handover: StateFlow<LocalHandoverReason?> = mutableHandover.asStateFlow()

    init {
        engines.wakeActivations?.let { standby ->
            runtime.scope.launch(runtime.dispatcher) {
                // The wake phrase is paused while the microphone is off: it is a microphone like the ear.
                combine(store.setup, controls.microphoneMuted) { setup, muted -> setup.wakeWord && !muted }
                    .distinctUntilChanged().collect { standby.listening(it) }
            }
            runtime.scope.launch(runtime.dispatcher) {
                standby.activations.collect { event ->
                    if (!closing.value && event is VoiceActivationEvent.Activated) {
                        offer(Command.Start(sessions.open(), VoiceActivationKind.WAKE_WORD))
                    }
                }
            }
        }
        // The host moving the voice selection to another device ends voice mode here, calmly (not an error, no retry).
        DisplacementFollow(shared, runtime.scope, runtime.dispatcher).launch(deviceSession::stamp) { stamp ->
            offer(Command.Live { callSupport.displaced(stamp) })
        }
        runtime.scope.launch(runtime.dispatcher) { store.setup.collect { offer(Command.SetupChanged) } }
        shared?.let { host ->
            runtime.scope.launch(runtime.dispatcher) { host.state.collect { offer(Command.SetupChanged) } }
            // Learn the shared setup up front, so the first press already knows whether the host has one.
            runtime.scope.launch(runtime.dispatcher) { host.refresh() }
        }
    }

    /**
     * The voice button (and the status strip's Interrupt): while the reply is being spoken it stops
     * it at once (the speaker is flushed, not drained) and voice mode listens again, without
     * leaving voice mode; nothing happens if the reply has already ended when the press is applied.
     * Otherwise it stops voice mode while it is [VoiceModeState.active], or checks the setup, then
     * the microphone permission, then starts. Call from the UI thread.
     */
    fun press(): VoicePress = when {
        closing.value -> VoicePress.IGNORED
        mutableState.value == VoiceModeState.Speaking -> VoicePress.INTERRUPTED.also { offer(Command.Interrupt) }
        mutableState.value.active -> VoicePress.STOPPED.also { stop() }
        else -> pressToStart()
    }

    /** Setup first, then the microphone permission, then start. */
    private fun pressToStart(): VoicePress {
        val setup = store.setup.value
        // While the host's shared setup is still being read, starting decides once it is known.
        val gap = if (routing.pending) null else routing.gapNow(setup)
        gap?.let {
            offer(Command.Idle(VoiceModeState.NeedsSetup(it)))
            return VoicePress.OPEN_SETUP
        }
        if (microphone.granted()) return VoicePress.STARTED.also { start() }
        microphone.request { allowed -> if (allowed) start() else offer(Command.Idle(VoiceModeState.NeedsMicPermission)) }
        return VoicePress.ASKED_PERMISSION
    }

    /**
     * Moves voice mode from the turn-based loop to a live full-duplex call, carrying [seed] over. The
     * entry for engines that decide a turn needs a call (and for a dedicated call button): it applies
     * the same rules as a press. A gap in the setup, a missing microphone permission (asked for, then
     * the call starts if granted) and a missing conversation settle in their usual states, and the
     * loop, if one is running, is left alone then. When the call ends the loop comes back if one was
     * running; a conversation change, [stop] and [shutdown] end the call like they end a loop. Does
     * nothing while a call is already running or when [VoiceEngineFactory.liveCalls] is unavailable. Call from the
     * thread that presses, like [start].
     */
    fun escalate(seed: LiveVoiceSeed = LiveVoiceSeed()) {
        if (closing.value || engines.liveCalls == null) return
        // A running session keeps its own chat session; only a cold start opens one (UI thread).
        val opened = if (mutableState.value.active) null else sessions.open()
        // The call button is the person choosing this device: the call takes the voice device over from another one.
        val explicit = DeviceIntent.TAKE_OVER
        if (mutableState.value.active || microphone.granted()) {
            return offer(Command.Live { callSupport.escalateNow(seed, opened, explicit) })
        }
        microphone.request { allowed ->
            if (allowed) offer(Command.Live { callSupport.escalateNow(seed, opened, explicit) })
            else offer(Command.Idle(VoiceModeState.NeedsMicPermission))
        }
    }

    /** Starts listening (after a failure, starts over), skipping the permission check. */
    fun start() = offer(Command.Start(sessions.open()))

    /** Stops voice mode and releases the microphone and the speaker. */
    fun stop() {
        commands.trySend(Command.Stop(STOP_REQUESTED))
    }

    /** After a failure: retries the kept capture, sends again the utterance whose answer failed, or listens again. */
    fun retry() = offer(Command.Retry(sessions.open()))

    /**
     * Stops voice mode for good: releases the engines (each wait bounded by the loop's release
     * budget) and ends the controller's coroutine. Finishes even if the caller is cancelled, and when
     * the owner's scope was already cancelled it releases in the caller. Later presses are ignored.
     */
    suspend fun shutdown(): Unit = withContext(NonCancellable) {
        closing.value = true
        val done = CompletableDeferred<Unit>()
        if (commands.trySend(Command.Close(done)).isSuccess) {
            processor.invokeOnCompletion { done.complete(Unit) }
            done.await()
        }
        processor.join()
        // The owner's scope ended the processor before it saw the close: release here instead.
        end(VoiceModeState.Off)
        commands.close()
    }

    private fun offer(command: Command) {
        if (!closing.value) commands.trySend(command)
    }

    private suspend fun apply(command: Command) {
        when (command) {
            is Command.Start -> begin(command.session, command.kind)
            is Command.Stop -> end(VoiceModeState.Off, command.reason)
            is Command.Retry -> retryOrBegin(command.session)
            is Command.Live -> command.action()
            is Command.Close -> end(VoiceModeState.Off, SHUTDOWN).also { command.done.complete(Unit) }
            else -> applyQuick(command)
        }
    }

    /** The commands that neither start nor end a session. */
    private fun applyQuick(command: Command) {
        when (command) {
            Command.Interrupt -> {
                live?.interruptSpeech()
                call?.driver?.interrupt()
            }
            // A prompt for a setup that is now complete clears, unless a session started meanwhile.
            Command.SetupChanged -> if (idle && routing.completes(mutableState.value)) {
                mutableState.value = VoiceModeState.Off
            }
            // Shows why nothing started, unless a session started meanwhile.
            is Command.Idle -> if (idle) mutableState.value = command.state
            else -> Unit
        }
    }



    private val idle: Boolean get() = live == null && call == null

    private suspend fun retryOrBegin(session: VoiceChatSession?) {
        if (call != null) return
        val current = live ?: return begin(session)
        val loop = current.loop
        val state = loop.state.value
        // Retry is the person asking again on this device (the card shown after a refused device selection included).
        current.request.deviceIntent = DeviceIntent.TAKE_OVER
        deviceSession.renew()
        when {
            state.retryableCapture != null -> loop.retryCapture()
            state.replyRetryable -> loop.retryReply()
            else -> loop.activate(VoiceActivationKind.TAP)
        }
    }

    private suspend fun begin(opened: VoiceChatSession?, kind: VoiceActivationKind = VoiceActivationKind.TAP) {
        val running = live
        val wake = kind == VoiceActivationKind.WAKE_WORD
        if (wake) running?.wake()
        // A wake hit starts nothing while the microphone is off (its phrase is paused) or before setup is ready.
        if (wake && isWokenSilently(controls.microphoneMuted.value)) return
        if (!routing.starts(kind, running, microphone::granted, call != null)) return
        end(VoiceModeState.Off, RESTARTED)
        val setup = store.setup.value
        val route = routing.resolve(setup)
        routing.gap(setup, route)?.let { gap ->
            mutableState.value = VoiceModeState.NeedsSetup(gap)
            return
        }
        val session = opened?.let(::BoundVoiceChatSession)
        if (session == null) {
            mutableState.value = VoiceModeState.NeedsConversation
            return
        }
        callSupport.startLoop(session, kind, kind.deviceIntent())
    }

    private fun launchLoop(
        session: BoundVoiceChatSession,
        setup: VoiceSetup,
        route: VoiceRoute,
        intent: DeviceIntent,
    ): LiveVoice? {
        val job = SupervisorJob(runtime.scope.coroutineContext[Job])
        val scope = runtime.scope + job + runtime.dispatcher
        val request = callSupport.engineRequest(session, setup, route, scope)
        request.deviceIntent = intent
        val built = runCatching { engines.create(request) }
        val error = built.exceptionOrNull()
        if (error is CancellationException) throw error
        val set = built.getOrNull()
        if (set == null) {
            job.cancel()
            mutableState.value = VoiceModeState.Error(error.preparationCode())
            return null
        }
        deviceSession.begin(request.ownership.takeIf { set.usesHostDevice })
        val loopConfig = config.copy(voiceInterrupts = config.voiceInterrupts && set.bargeInByVoice)
        val hangUp = GoodbyeHangup(scope, goodbyeGrace) { offer(Command.Stop(USER_GOODBYE)) }
        val (heard, mouth) = controls.engines(set.engines.ear, set.engines.mouth)
        val ear = hangUp.watching(heard)
        val loop = VoiceLoop(set.engines.copy(ear = ear, mouth = mouth), loopConfig, runtime.copy(scope = scope, observer = telemetry.loop))
        val follower = HostDeviceFollow(
            usesHostDevice = set.usesHostDevice,
            publish = { state -> mutableState.value = projectLoopState(state, routing.failureGap(setup, route, set)) },
            leave = {
                // Witnessed now, asked when the command runs: a Retry processed in between replaces the refusal this one saw.
                val current = deviceSession.unchanged()
                offer(Command.Live { callSupport.leaveDevice(loop, current) })
            },
        ).launch(scope, loop)
        val goodbye = scope.launch { loop.state.collect(hangUp::follow) }
        val tracer = scope.launch { loop.state.distinctUntilChangedBy { it.diagnosticKey() }.collect(telemetry::loopState) }
        val watcher = scope.launch { session.awaitMove { commands.send(Command.Stop(CONVERSATION_CHANGED)) } }
        // Half-duplex, the ear ignores the microphone while the reply plays: the level reads 0 at
        // once rather than decaying from the last thing the person said.
        val muteWhileSpeaking = !set.bargeInByVoice
        val hearing = scope.launch {
            publishLevel(
                loop.state.map { state ->
                    if (muteWhileSpeaking && state.phase == VoicePhase.SPEAKING) VoiceLevelMeter.MUTED else state.inputLevel.value
                },
                mutableMicrophoneLevel,
            )
        }
        val playing = scope.launch { publishLevel(loop.state.map { it.outputLevel.value }, mutablePlaybackLevel) }
        val words = scope.launch {
            loop.state.map { it.partialTranscript }.distinctUntilChanged().collect { mutablePartialTranscript.value = it }
        }
        val speechNotice = scope.launch { store.watchSpeaker(mutableHandover) }
        val handedOver = scope.launch { set.handover.collect { reason -> if (reason != null) mutableHandover.value = reason } }
        val controlled = scope.launch { controls.follow(loop.state) }
        val called = scope.launch {
            loop.escalations.collect { escalation ->
                val seed = LiveVoiceSeed(turn = escalation.turn, wantsSeedAudio = escalation.wantsSeedAudio)
                offer(Command.Live {
                    if (live?.loop === loop) callSupport.escalateNow(seed, session, DeviceIntent.CLAIM)
                })
            }
        }
        val watchers = listOf(follower, goodbye, tracer, watcher, hearing, playing, words, speechNotice, handedOver, controlled, called)
        return LiveVoice(loop, set, job, watchers, session, request)
    }

    /** Releases the live session, if any (reporting [reason]), and then publishes [next]. Completes even when cancelled. */
    private suspend fun end(next: VoiceModeState, reason: String = SHUTDOWN) = withContext(NonCancellable) {
        val current = live
        val running = call
        live = null
        call = null
        callSession = null
        deviceSession.end()
        if (current != null || running != null) telemetry.stopped(reason)
        current?.let { callSupport.releaseLoop(it) }
        running?.let { callSupport.release(it) }
        // The loop already gave the microphone back when it went to rest; this covers a session that never got that far.
        engines.wakeActivations?.reclaim()
        mutableMicrophoneLevel.value = 0f
        mutablePlaybackLevel.value = 0f
        mutableLiveWords.value = null
        mutableLiveContextUnavailable.value = false
        mutablePartialTranscript.value = null
        store.speakerFailed.value = false
        mutableHandover.value = null
        controls.endSession()
        mutableState.value = next
    }

    private inner class CallSupport {
        /**
         * The request for one session's engines on [route]. Through the host this device's own key is
         * never handed to the engines; the grants are read live, with this device's audio acknowledgement.
         */
        fun engineRequest(
            session: VoiceChatSession,
            setup: VoiceSetup,
            route: VoiceRoute,
            scope: CoroutineScope,
        ): VoiceEngineRequest {
            val apiKey = if (route is VoiceRoute.Host) null else store.apiKey()
            val grants = VoiceEndpointGrantSource { store.setup.value.effectiveGrants }
            return VoiceEngineRequest(session, setup, apiKey, grants, scope, VoiceSessionServices(telemetry, controls), route)
        }

        /**
         * The host says another device took the voice selection (confirmed against the host's current standing, with the stamp
         * read before it was asked): a running session that holds the device ends, calmly, and says why. A confirmation under an
         * older stamp is ignored; so is a session on a speech server of its own, and a start whose takeover has not selected the
         * device yet (a loop with the takeover unspent, a call still connecting).
         */
        suspend fun displaced(stamp: Long) {
            if (deviceSession.confirms(stamp)) leaveDevice(live?.loop) { true }
        }

        /**
         * Ends the running session, calmly, for the host's voice device being another one's. [only] names the loop it is about (null for
         * a call), and [current] is asked now whether the reason still holds: a refusal a retry has since replaced no longer does.
         */
        suspend fun leaveDevice(only: VoiceLoop?, current: () -> Boolean) {
            if (live?.loop === only && current()) end(VoiceModeState.MovedToAnotherDevice, DISPLACED)
        }

        /**
         * Builds and starts a loop on [session], activated by [kind], with [intent] for the host's voice device. The setup and the
         * route are the ones known now: the caller has just read the shared setup, so it is not read again (a second read could see
         * a setup cleared since and send the session Direct); the pair is checked for a gap before anything launches, and a
         * failure to build is the state.
         */
        suspend fun startLoop(session: BoundVoiceChatSession, kind: VoiceActivationKind, intent: DeviceIntent) {
            val setup = store.setup.value
            val route = routing.now(setup)
            routing.gap(setup, route)?.let { gap ->
                mutableState.value = VoiceModeState.NeedsSetup(gap)
                return
            }
            val selected = if (routing.phone) setup.copy(endpoint = ca.oculair.baken.data.voice.VoiceEndpointSettings()) else setup
            val started = launchLoop(session, selected, route, intent) ?: return
            live = started
            mutableBargeInByVoice.value = started.set.bargeInByVoice
            telemetry.started(echoCancelled = started.set.echoCancelled, bargeInByVoice = started.set.bargeInByVoice)
            mutableState.value = VoiceModeState.Listening
            started.loop.activate(kind)
        }

        /** Stops [current]'s loop and releases its engines; the microphone and speaker are free when this returns. */
        suspend fun releaseLoop(current: LiveVoice) {
            current.watchers.forEach { it.cancel() }
            current.loop.shutdown()
            current.set.release()
            current.job.cancelAndJoin()
        }

        /**
         * Swaps the loop (if any) for a live call on the same chat session, under the same rules as a
         * start: the setup, the host route and the conversation. Anything missing leaves the loop running.
         */
        suspend fun escalateNow(seed: LiveVoiceSeed, opened: VoiceChatSession?, intent: DeviceIntent) {
            val factory = engines.liveCalls
            if (call != null || factory == null) return handleUnavailableCall(seed)
            val running = live
            val setup = store.setup.value
            val route = routing.resolve(setup)
            val session = running?.session ?: opened?.let(::BoundVoiceChatSession)
            val ownership = DeviceOwnership.forCall(intent)
            if (route !is VoiceRoute.Host) return refuse(VoiceModeState.Error(VoiceErrorCode.UNAVAILABLE), "Error")
            routing.callGap(setup, route)?.let { return refuse(VoiceModeState.NeedsSetup(it), "NeedsSetup") }
            if (session == null) return refuse(VoiceModeState.NeedsConversation, "NeedsConversation")
            // Joins the loop's turn timings (same tMs clock) to the call's marks, which carry the same turn id.
            telemetry.event("live.escalated", "turnId" attr seed.turn?.value, "fromLoop" attr (running != null))
            val request = LiveVoiceCallRequest(
                seed, route, session.state.value.conversation, session.agentId ?: session.focusedAgentId,
                controls.microphoneMuted, controls::speaker, ownership,
            )
            startCall(prepare(factory, request), session, ownership)
        }

        /** Starts the [prepared] call, or settles why there is none: the factory refused, or failed. */
        private suspend fun startCall(prepared: Result<LiveVoiceDriver?>, session: BoundVoiceChatSession, ownership: DeviceOwnership) {
            val driver = prepared.getOrNull()
            when {
                driver != null -> switchToCall(driver, session, ownership)
                prepared.isFailure -> refuse(VoiceModeState.Error(VoiceErrorCode.PREPARATION_FAILED), "PreparationFailed")
                else -> refuse(VoiceModeState.Error(VoiceErrorCode.UNAVAILABLE), "NoDriver")
            }
        }

        /** Shows [problem] unless a loop is running, which is left alone; the call does not start. */
        private fun refuse(problem: VoiceModeState, reason: String) {
            if (live == null) mutableState.value = problem
            telemetry.event("live.refused", "reason" attr reason)
        }

        /** The driver [factory] builds for [request] (null when it refuses), or the failure it threw; cancellation propagates. */
        private fun prepare(factory: LiveVoiceCalls, request: LiveVoiceCallRequest): Result<LiveVoiceDriver?> = try {
            Result.success(factory.create(request))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedFailure: Exception) {
            Result.failure(expectedFailure)
        }

        private suspend fun switchToCall(driver: LiveVoiceDriver, session: BoundVoiceChatSession, ownership: DeviceOwnership) {
            val running = live
            // The loop gives up the microphone and the speaker before the call opens them.
            live = null
            running?.let { releaseLoop(it) }
            if (running == null) telemetry.started()
            mutableMicrophoneLevel.value = 0f
            mutablePlaybackLevel.value = 0f
            mutableLiveWords.value = null
            mutableLiveContextUnavailable.value = false
            mutablePartialTranscript.value = null
            deviceSession.begin(ownership)
            callSession = session
            call = callSupport.launchCall(driver, session, resumeLoop = running != null)
            telemetry.event("live.started", "fromLoop" attr (running != null))
            mutableState.value = VoiceModeState.Connecting
        }

        /**
         * The call [ended] with [outcome] by itself (the person's stop and a conversation change end it
         * through [end] instead). The loop comes back when one was running, except after a failure, which
         * stops voice mode with the call's code.
         */
        suspend fun liveEnded(ended: LiveVoiceCallHandle, outcome: LiveVoiceOutcome) {
            if (call !== ended) return
            call = null
            deviceSession.end()
            val session = callSession
            callSession = null
            ended.watchers.forEach { it.cancel() }
            ended.job.cancelAndJoin()
            telemetry.event("live.ended", "outcome" attr outcome::class.simpleName)
            mutableMicrophoneLevel.value = 0f
            mutablePlaybackLevel.value = 0f
            mutableLiveWords.value = null
            mutableLiveContextUnavailable.value = false
            mutablePartialTranscript.value = null
            if (outcome is LiveVoiceOutcome.Failed) {
                telemetry.stopped("liveFailed")
                controls.endSession()
                mutableState.value = callFailureState(outcome.code)
                return
            }
            val setup = store.setup.value
            val route = routing.resolve(setup)
            val loopCanResume = ended.resumeLoop && session != null && !closing.value
            if (loopCanResume && routing.gap(setup, route) == null) {
                // Resuming after a call is not a new start by the person: the loop claims a free device, never steals one.
                startLoop(session, VoiceActivationKind.TAP, DeviceIntent.CLAIM)
                return
            }
            telemetry.stopped("liveEnded")
            controls.endSession()
            mutableState.value = VoiceModeState.Off
        }

        /** Ends [running]: the driver releases the session, microphone, speaker and codecs before this returns. */
        suspend fun release(running: LiveVoiceCallHandle) {
            running.watchers.forEach { it.cancel() }
            running.job.cancelAndJoin()
        }

        fun launchCall(driver: LiveVoiceDriver, session: BoundVoiceChatSession, resumeLoop: Boolean): LiveVoiceCallHandle {
            val job = SupervisorJob(runtime.scope.coroutineContext[Job])
            val scope = runtime.scope + job + runtime.dispatcher
            val handle = LiveVoiceCallHandle(driver, job, resumeLoop)
            val states = driver.state
            handle.watchers += scope.launch {
                states.map { it.phase }.distinctUntilChanged().collect { phase ->
                    telemetry.event("live.state", "phase" attr phase.name)
                    project(phase)?.let { mutableState.value = it }
                }
            }
            handle.watchers += scope.launch { publishLevel(states.map { it.inputLevel }, mutableMicrophoneLevel) }
            handle.watchers += scope.launch { publishLevel(states.map { it.outputLevel }, mutablePlaybackLevel) }
            handle.watchers += scope.launch {
                driver.contextUnavailable.collect { mutableLiveContextUnavailable.value = it }
            }
            // The person's words of each finished turn, as the host heard them: the card shows them like the loop's,
            // while the reply is awaited and spoken; once the call is back to listening they are an old turn's, not shown.
            handle.watchers += scope.launch {
                states.map {
                    val heard = it.transcript.takeUnless { _ -> it.phase == LiveVoicePhase.LISTENING }
                    LiveCallWords(it.caption, heard, it.awaitingTranscript)
                }
                    .distinctUntilChanged().collect {
                        mutableLiveWords.value = it
                        mutablePartialTranscript.value = it.transcript
                    }
            }
            handle.watchers += scope.launch { session.awaitMove { commands.send(Command.Stop(CONVERSATION_CHANGED)) } }
            scope.launch {
                val outcome = driver.run()
                commands.trySend(Command.Live { liveEnded(handle, outcome) })
            }
            return handle
        }

        private suspend fun handleUnavailableCall(seed: LiveVoiceSeed) {
            if (call == null && seed.turn != null) end(VoiceModeState.Error(VoiceErrorCode.UNAVAILABLE), "live_unavailable")
        }
    }

    private companion object {
        /** A finished call is settled separately by the call owner. */
        fun project(phase: LiveVoicePhase): VoiceModeState? = when (phase) {
            LiveVoicePhase.CONNECTING -> VoiceModeState.Connecting
            LiveVoicePhase.LISTENING -> VoiceModeState.Listening
            LiveVoicePhase.HEARING -> VoiceModeState.Hearing
            LiveVoicePhase.THINKING -> VoiceModeState.WaitingForReply
            LiveVoicePhase.SPEAKING -> VoiceModeState.Speaking
            LiveVoicePhase.ENDED -> null
        }

        const val STOP_REQUESTED = "stopRequested"
        const val CONVERSATION_CHANGED = "conversationChanged"
        const val RESTARTED = "restarted"
        const val SHUTDOWN = "shutdown"
        const val DISPLACED = "displaced"
        const val USER_GOODBYE = "userGoodbye"

        /** The quiet after the farewell has played before a clear goodbye ends voice mode. */
        val GOODBYE_GRACE: Duration = 6.seconds

        /** Where a call that failed with [code] leaves voice mode: a refused device selection (the device is another one's) is no error. */
        fun callFailureState(code: VoiceErrorCode): VoiceModeState =
            if (code == VoiceErrorCode.DEVICE_NOT_SELECTED) VoiceModeState.MovedToAnotherDevice else VoiceModeState.Error(code)
    }

    private class LiveVoice(
        val loop: VoiceLoop,
        val set: VoiceEngineSet,
        val job: Job,
        val watchers: List<Job>,
        val session: BoundVoiceChatSession,
        /** The request the loop's engines were built from; its device intent is read for each turn. */
        val request: VoiceEngineRequest,
    ) {
        /** True while the loop has not failed: a start then leaves it running rather than restarting it. */
        val healthy: Boolean get() = loop.state.value.failure == null

        /** Resume wake listening between turns, never during a reply. */
        fun wake() {
            if (loop.state.value.phase == VoicePhase.IDLE) loop.activate(VoiceActivationKind.WAKE_WORD)
        }

        /** A tap while speaking: the loop stops playback, drops what was pending and listens. */
        fun interruptSpeech() {
            if (loop.state.value.phase == VoicePhase.SPEAKING) loop.activate(VoiceActivationKind.TAP)
        }
    }

    private sealed interface Command {
        class Start(val session: VoiceChatSession?, val kind: VoiceActivationKind = VoiceActivationKind.TAP) : Command

        data class Stop(val reason: String) : Command

        class Retry(val session: VoiceChatSession?) : Command

        /** A live-call step, applied in order with the other commands. */
        class Live(val action: suspend () -> Unit) : Command

        data object Interrupt : Command

        data object SetupChanged : Command

        data class Idle(val state: VoiceModeState) : Command

        class Close(val done: CompletableDeferred<Unit>) : Command
    }
}

/**
 * Steps a [VoiceLevelMeter] toward the latest of [readings] and publishes it into [out]: at most
 * once per [VoiceLevelMeter.INTERVAL_MILLIS], and only while the level still has somewhere to go
 * (a steady reading publishes nothing more). Readings arriving faster are conflated to the latest.
 */
private suspend fun publishLevel(readings: Flow<Float>, out: MutableStateFlow<Float>) = coroutineScope {
    val meter = VoiceLevelMeter()
    val latest = MutableStateFlow(0f)
    launch { readings.collect { latest.value = it } }
    while (true) {
        val reading = latest.first { !meter.settled(it) }
        out.value = meter.update(reading, VoiceLevelMeter.INTERVAL_MILLIS)
        delay(VoiceLevelMeter.INTERVAL_MILLIS)
    }
}


/**
 * Where a [VoiceModeController]'s sessions go and what they still lack: through [shared] (the host's
 * shared speech setup) when it is in force, else this device's own server.
 */
private class SessionRouting(
    private val store: VoiceSetupStore,
    private val engines: VoiceEngineFactory,
    private val shared: SharedVoiceSetup?,
) {
    val phone: Boolean get() = engines.deviceSpeech && store.phoneSpeech.value

    /** Whether a press cannot yet tell the route: the host's shared setup is still being read. */
    val pending: Boolean get() = shared?.pending == true

    /** Where a session would go now, by what is known without waiting. */
    fun now(setup: VoiceSetup): VoiceRoute =
        if (phone) VoiceRoute.Direct else shared?.route(setup.prefersDevice) ?: VoiceRoute.Direct

    /** Where a session goes, after reading the shared setup again. */
    suspend fun resolve(setup: VoiceSetup): VoiceRoute =
        if (phone) VoiceRoute.Direct else shared?.resolveRoute(setup.prefersDevice) ?: VoiceRoute.Direct

    /** What a session on [route] still lacks, given whether these engines would listen through the server. */
    fun gap(setup: VoiceSetup, route: VoiceRoute): VoiceSetupGap? {
        val noEndpoint = route == VoiceRoute.Direct && setup.endpoint.baseUrl == null
        if (phone) return null
        if (noEndpoint && engines.deviceSpeech) return null
        return setup.gapFor(route, engines.listensOnServer(setup, route))
    }

    /**
     * What a live call on [route] still lacks. A call always sends the microphone to the host, so it
     * needs this device's acknowledgement for the host's origin whichever recogniser the loop uses.
     */
    fun callGap(setup: VoiceSetup, route: VoiceRoute.Host): VoiceSetupGap? =
        gap(setup, route) ?: VoiceSetupGap.NO_DEVICE_ACK.takeIf { route.origin == null || setup.hostAudioAck != route.origin }

    /** What a session started now would still lack. */
    fun gapNow(setup: VoiceSetup): VoiceSetupGap? = gap(setup, now(setup))

    /**
     * Whether a wake hit may start a session: none runs ([idle]), and the setup, the microphone grant and
     * the route are ready. Checked in that order; [granted] is asked only when the setup is complete.
     */
    /** Whether [kind] starts a session beside the one [running]: nothing runs, and a wake hit is admitted. */
    fun starts(kind: VoiceActivationKind, running: LiveVoice?, granted: () -> Boolean, calling: Boolean): Boolean {
        if (calling || running?.healthy == true) return false
        return kind != VoiceActivationKind.WAKE_WORD || admitsWake(idle = running == null, granted)
    }

    fun admitsWake(idle: Boolean, granted: () -> Boolean): Boolean =
        idle && gapNow(store.setup.value) == null && granted() && !pending

    /** Whether [state] asks for a setup that the stored and shared setup now complete. */
    fun completes(state: VoiceModeState): Boolean = state is VoiceModeState.NeedsSetup && gapNow(store.setup.value) == null

    /**
     * The setup gap a loop failure points to: a refused permission is a missing acknowledgement only
     * where this session listens through the server (its own ear, or the ear it handed over to).
     */
    fun failureGap(setup: VoiceSetup, route: VoiceRoute, set: VoiceEngineSet): VoiceSetupGap? {
        val serverEar = engines.listensOnServer(setup, route) ||
            set.handover.value?.let { it != LocalHandoverReason.SERVER_UNAVAILABLE && it != LocalHandoverReason.ENGINE_UNAVAILABLE } == true
        return store.setup.value.gapFor(route, serverEar)
    }
}

private fun Throwable?.preparationCode(): VoiceErrorCode =
    (this as? ca.oculair.baken.data.voice.CodedSpeechFailure)?.code ?: VoiceErrorCode.PREPARATION_FAILED

private suspend fun VoiceSetupStore.watchSpeaker(notice: MutableStateFlow<LocalHandoverReason?>) {
    speakerFailed.collect { if (it) notice.value = LocalHandoverReason.SPEAKER_UNAVAILABLE }
}
