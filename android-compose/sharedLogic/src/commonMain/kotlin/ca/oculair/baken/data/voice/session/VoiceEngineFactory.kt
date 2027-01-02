package ca.oculair.baken.data.voice.session

import ca.oculair.baken.data.voice.session.listening.ServerFirstEar
import ca.oculair.baken.data.voice.session.listening.localReason
import ca.oculair.baken.data.voice.session.listening.ServerFirstRecognizer
import ca.oculair.baken.data.voice.session.listening.serverDefault
import ca.oculair.baken.data.voice.local.PreparedRecognizer
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.audio.AudioEncoding
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.CaptureSession
import ca.oculair.baken.data.voice.audio.CapturingEar
import ca.oculair.baken.data.voice.audio.device.RecoveringFrameSource
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrantSource
import ca.oculair.baken.data.voice.endpoint.EndpointSpeechSynthesizer
import ca.oculair.baken.data.voice.endpoint.EndpointTranscriber
import ca.oculair.baken.data.voice.endpoint.EndpointVoiceMouth
import ca.oculair.baken.data.voice.endpoint.MouthOptions
import ca.oculair.baken.data.voice.endpoint.SpeechApiKey
import ca.oculair.baken.data.voice.endpoint.SpeechEndpointClient
import ca.oculair.baken.data.voice.endpoint.SpeechEndpointConfig
import ca.oculair.baken.data.voice.endpoint.StreamingSpeechSynthesizer
import ca.oculair.baken.data.voice.SpeechEndpointUrl
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrant
import ca.oculair.baken.data.voice.consent.VoiceEndpointPayload
import ca.oculair.baken.data.voice.host.client.DeviceIntent
import ca.oculair.baken.data.voice.host.client.DeviceOwnership
import ca.oculair.baken.data.voice.host.client.HostSpeechSynthesizer
import ca.oculair.baken.data.voice.host.client.HostSpeechTranscriber
import ca.oculair.baken.data.voice.host.client.VoiceRoute
import ca.oculair.baken.data.voice.live.call.LiveVoiceCalls
import ca.oculair.baken.data.voice.loop.MicrophoneHandoff
import ca.oculair.baken.data.voice.loop.VoiceEngines
import ca.oculair.baken.data.voice.session.choice.SharedEarMicrophone
import ca.oculair.baken.data.voice.output.VoiceSessionControls
import ca.oculair.baken.data.voice.responder.VoiceChatResponder
import ca.oculair.baken.data.voice.responder.VoiceChatSession
import ca.oculair.baken.data.voice.session.telemetry.TelemetryMouth
import ca.oculair.baken.data.voice.session.telemetry.TelemetryPlayer
import ca.oculair.baken.data.voice.session.telemetry.TelemetryResponder
import ca.oculair.baken.data.voice.session.telemetry.TelemetrySynthesizer
import ca.oculair.baken.data.voice.session.telemetry.TelemetryTranscriber
import ca.oculair.baken.data.voice.session.telemetry.TelemetryVoiceChatSession
import ca.oculair.baken.data.voice.session.telemetry.VoiceEarTelemetry
import ca.oculair.baken.data.voice.session.telemetry.VoiceTelemetry
import ca.oculair.baken.data.voice.speaker.BargeInGate
import ca.oculair.baken.data.voice.vad.ear.EarlyTurns
import ca.oculair.baken.data.voice.vad.ear.LivePartials
import ca.oculair.baken.data.voice.vad.ear.SpeechTranscriber
import ca.oculair.baken.data.voice.vad.ear.VadEarConfig
import ca.oculair.baken.data.voice.vad.ear.VadVoiceEar
import io.ktor.client.engine.HttpClientEngine
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.local.LocalEarConfig
import ca.oculair.baken.data.voice.local.LocalHandoverReason
import ca.oculair.baken.data.voice.local.LocalSpeechAvailability
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.local.LocalVoiceEar
import ca.oculair.baken.data.voice.local.UnavailableRecognizer
import ca.oculair.baken.data.voice.local.VoiceEarFallback
import ca.oculair.baken.data.voice.session.telemetry.LocalEarTelemetry
import ca.oculair.baken.data.voice.session.telemetry.attr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.TimeSource

/** What one voice session's engines are built from. Its [toString] carries no address or key. */
class VoiceEngineRequest internal constructor(
    /** The chat the utterances go to and the replies come from. */
    val session: VoiceChatSession,
    /** The stored setup; its endpoint is configured and consented. */
    val setup: VoiceSetup,
    /** The stored API key, if any. */
    val apiKey: SpeechApiKey?,
    /** The live grants, checked before every request (a withdrawn consent takes effect at once). */
    val grants: VoiceEndpointGrantSource,
    /** The session's scope; the mouth's workers run in it. */
    val scope: CoroutineScope,
    /** Where the engines report their decisions, and the controls they follow. */
    internal val services: VoiceSessionServices,
    /** Where speech goes: through the host's shared server, or straight to this device's own. */
    val route: VoiceRoute = VoiceRoute.Direct,
) {
    /** This session's standing with the host's voice device: one value, so a turn and the controller always read it whole. */
    internal val onDevice get() = route == VoiceRoute.Direct && setup.endpoint.baseUrl == null
    internal val ownership = DeviceOwnership.forLoop(DeviceIntent.NONE)

    /**
     * What this session's next turn may do about the host's active voice device: an explicit start sets a takeover, the wake phrase
     * leaves it [DeviceIntent.NONE], and the controller sets a takeover again when the person explicitly retries.
     */
    internal var deviceIntent: DeviceIntent
        get() = ownership.intent
        set(value) = ownership.begin(value)

    /**
     * The intent for the turn being sent now. A takeover is one act, spent on the turn that makes it: the session's later turns
     * only claim a free device, so a device that was displaced without hearing of it is refused (and says so) rather than taking
     * the device back from the one the person moved to. A retry is a new act and sets it again.
     */
    internal fun nextDeviceIntent(): DeviceIntent = ownership.spend()

    /** The host accepted the selection the turn that spent the takeover sent: the device is this session's now. */
    internal fun deviceSelected() = ownership.accepted()

    /** Whether the host has accepted this session as the device's holder. */
    internal val holdsDevice: Boolean get() = ownership.holds

    /**
     * A request whose engines report with their own clock (it starts at the first `mode.started`)
     * and follow controls of their own (unmuted, at the setup's speed).
     */
    constructor(
        session: VoiceChatSession,
        setup: VoiceSetup,
        apiKey: SpeechApiKey?,
        grants: VoiceEndpointGrantSource,
        scope: CoroutineScope,
    ) : this(session, setup, apiKey, grants, scope, VoiceSessionServices.standalone(setup), VoiceRoute.Direct)

    /** Where the engines report their decisions, timed from the session's start. */
    internal val telemetry: VoiceTelemetry get() = services.telemetry

    /** The mutes, speed, warm-up and audio meter the engines follow. */
    internal val controls: VoiceSessionControls get() = services.controls

    override fun toString(): String = "VoiceEngineRequest(keySet=${apiKey != null}, route=$route)"
}

/**
 * One session's engines, and how to let go of what they hold once the loop has shut down; with
 * whether the microphone path is [echoCancelled] and whether these engines let the person
 * interrupt by speaking ([bargeInByVoice]; false means a half-duplex ear that ignores the
 * microphone while the app speaks, so only a press interrupts).
 */
class VoiceEngineSet(
    /** The ear, responder and mouth. */
    val engines: VoiceEngines,
    /** Whether the platform cancels the app's own playback out of the microphone. */
    val echoCancelled: Boolean = false,
    /** Whether speech over the app's output interrupts it. */
    val bargeInByVoice: Boolean = true,
    /** Why the local ear handed listening over to the server mid-session; null while it has not (or never listened locally). */
    val handover: StateFlow<LocalHandoverReason?> = MutableStateFlow(null),
    /**
     * Whether this session's turns go through the host and so take part in the host's one active voice device (the host-triage
     * loop). A session on a speech server of its own is independent of it: another device taking the selection cannot end it.
     */
    val usesHostDevice: Boolean = false,
    private val onRelease: () -> Unit,
) {
    /** Releases the engines' resources (the retained capture, the HTTP client). Call once, after the loop's shutdown. */
    fun release() = onRelease()
}

/** What a controller hands every session's engines: its telemetry and its live controls. */
internal class VoiceSessionServices(
    /** Where the engines report their decisions. */
    val telemetry: VoiceTelemetry,
    /** The controls the engines follow. */
    val controls: VoiceSessionControls,
) {
    /** Factories. */
    companion object {
        /** Services of their own, for a request built outside a controller. */
        fun standalone(setup: VoiceSetup): VoiceSessionServices {
            val speed = MutableStateFlow(setup.tuning.speechSpeed)
            val controls = VoiceSessionControls(TimeSource.Monotonic, speed, saveSpeed = { speed.value = it })
            return VoiceSessionServices(VoiceTelemetry(), controls)
        }
    }
}

/** Builds the engines for one voice session. */
fun interface VoiceEngineFactory {
    /** Whether an absent server can be replaced by device speech. */
    val deviceSpeech: Boolean get() = false

    /** The engines for [request]. */
    fun create(request: VoiceEngineRequest): VoiceEngineSet

    /** Optional host-backed live-call capability; null means escalation is unavailable. */
    val liveCalls: LiveVoiceCalls? get() = null

    /**
     * Whether a session for [setup] would listen through the speech server rather than the device's
     * own recogniser; the default assumes it does.
     */
    fun listensOnServer(setup: VoiceSetup): Boolean = true

    /** Account for a route that reports no transcription before requesting its audio grant. */
    fun listensOnServer(setup: VoiceSetup, route: VoiceRoute): Boolean = listensOnServer(setup)

    /** The optional foreground wake listener associated with this factory. */
    val wakeActivations: ca.oculair.baken.data.voice.session.choice.WakeActivations? get() = null
}

/**
 * The voice engines over a platform's [audio], speaking and listening through the route the request
 * names ([VoiceEngineRequest.route]).
 *
 * - **Through the host** ([VoiceRoute.Host]): the speech server the host shares with every device,
 *   reached over the host connection. The server ear transcribes each turn (and its live partials)
 *   with `voice.transcribe` after checking this device's own audio acknowledgement; the mouth
 *   streams PCM with `voice.speech`, one request at a time (the host serves one per connection), at
 *   the server's normal speed, naming the session's agent so the host speaks it in the voice core
 *   of that agent's own `voice` memory block. This device's key and HTTP client are never used.
 * - **Directly** ([VoiceRoute.Direct]): this device's own speech server through a fresh HTTP client on
 *   an engine from [httpEngine], closed on release; the mouth keeps two requests in flight and asks
 *   for the stored speed.
 *
 * Either way the ear follows the person's [VoiceListening] setting ([ListeningChoice]): the device's
 * own recogniser ([VoiceAudio.localRecognizer]) through a [LocalVoiceEar], paused while the app
 * speaks unless the recogniser is echo-cancelled, with the server ear as its fallback under
 * Automatic; or a voice-activity ear on the microphone (reopened when a device goes away) that
 * transcribes each turn through the speech server, half-duplex where the microphone is not
 * echo-cancelled and the person has not asked to interrupt by speaking. The agent's chat is the
 * responder, and the mouth plays each segment while it streams in, up to three sentences ahead. The
 * request's controls mute the microphone and the speaker, get each segment's audio length, and warm
 * the speech connection when the person starts speaking; the server ear ends a turn after the stored
 * end-of-turn silence and, when live partials are on, reports the person's words live and offers
 * them early when they already cover a closed turn (and, with an early-turn pause stored, offers a
 * turn's words after that pause; see [EarlyTurns]). Every engine
 * reports its decisions as `VoiceMode` telemetry (states, reasons, ids, counts and levels; never
 * audio, text, the key or the address), and each speech request and playback stream reports its
 * stages (`speech.request.*`, `speech.firstFrame`, `playback.*`), so a reply that is never heard
 * shows where it stopped.
 */
class EndpointVoiceEngineFactory(
    private val audio: VoiceAudio,
    private val httpEngine: () -> HttpClientEngine,
    private val format: AudioFrameFormat = AudioFrameFormat(),
    /**
     * The wake-word standby, when the person opted in: a voice-activity ear then reads its shared
     * microphone, from the wake hit's position on, so the words said right after the phrase are heard.
     */
    private val wake: () -> SharedEarMicrophone? = { null },
    override val liveCalls: LiveVoiceCalls? = null,
    /**
     * Who may interrupt a reply by speaking, asked once per session: an enrolled voice's [BargeInGate]
     * (built at that session's [VoiceTuning.speakerThreshold]), or null (no enrollment) to let every
     * confirmed barge-in through as before.
     */
    private val bargeInGate: (VoiceTuning) -> BargeInGate? = { null },
) : VoiceEngineFactory {
    override val deviceSpeech: Boolean get() = audio.deviceSpeech

    override fun create(request: VoiceEngineRequest): VoiceEngineSet {
        // Clear the previous session’s microphone sharing decision.
        wake()?.earShares(false)
        if (request.onDevice) return deviceEngines(request)
        val speech = speechFor(request)
        val throughHost = request.route is VoiceRoute.Host
        val telemetry = request.telemetry
        telemetry.event("speech.route", "route" attr if (throughHost) "host" else "direct")
        val hearing = hearing(request, speech)
        val controls = request.controls
        val selected = audio.selectedSpeech(request.scope, speech.synthesizer)
        val output = selected ?: speech.synthesizer
        controls.warmUpWith { output.warm() }
        val inFlight = if (throughHost) HOST_IN_FLIGHT else DIRECT_IN_FLIGHT
        val options = MouthOptions(maxInFlight = if (selected == null) inFlight else 1, speed = controls::speed, meter = controls.meter)
        val speaker = controls.speaker(TelemetryPlayer(audio.speaker(request.scope), telemetry))
        val synthesizer = TelemetrySynthesizer(output, telemetry)
        val mouth = TelemetryMouth(EndpointVoiceMouth(synthesizer, speaker, request.scope, options), telemetry)
        val session = TelemetryVoiceChatSession(request.session, telemetry)
        val responder = TelemetryResponder(VoiceChatResponder(session), telemetry, session)
        val engines = VoiceEngines(ear = hearing.ear, responder = responder, mouth = mouth, handoff = wake() ?: MicrophoneHandoff.None)
        return VoiceEngineSet(engines, hearing.echoCancelled, hearing.bargeInByVoice, hearing.handover) {
            hearing.close()
            selected?.close()
            speech.close()
        }
    }

    private fun deviceEngines(request: VoiceEngineRequest): VoiceEngineSet {
        val local = audio.localRecognizer() ?: UnavailableRecognizer
        val capture = (local as? PreparedRecognizer)?.let { capture(request, halfDuplex = true).also(it::attach) }
        val device = LocalVoiceEar(local, config = LocalEarConfig(pauseDuringOutput = true))
        if (capture != null) device.beforePlatformOpen = capture::releaseMicrophone
        val ear = capture?.let { CapturingEar(device, it) } ?: device
        val controls = request.controls
        val speaker = controls.speaker(audio.speaker(request.scope))
        // One engine write at a time; the player consumes independently of the synthesis slot.
        val options = MouthOptions(maxInFlight = 1, prefetch = 1, speed = controls::speed, meter = controls.meter)
        val speech = audio.openSpeech(request.scope) ?: throw ca.oculair.baken.data.voice.audio.port.SpeechFailure.EngineMissing()
        val mouth = EndpointVoiceMouth(speech, speaker, request.scope, options)
        val engines = VoiceEngines(ear, VoiceChatResponder(request.session), mouth, wake() ?: MicrophoneHandoff.None)
        return VoiceEngineSet(engines, bargeInByVoice = false) {
            capture?.stop()
            device.close()
            speech.close()
        }
    }

    override fun listensOnServer(setup: VoiceSetup): Boolean {
        val local = audio.localRecognizer()
        if (local is ServerFirstRecognizer) return setup.listening != VoiceListening.LOCAL
        val availability = local?.availability(null) ?: LocalSpeechAvailability.UNAVAILABLE
        return ListeningChoice.resolve(setup.listening, availability) == ListeningRoute.SERVER
    }

    override fun listensOnServer(setup: VoiceSetup, route: VoiceRoute): Boolean {
        val local = audio.localRecognizer()
        if (setup.listening != VoiceListening.AUTOMATIC || local !is ServerFirstRecognizer) return listensOnServer(setup)
        return !local.availability(null).available || route.localReason() == null
    }

    /** The transcriber and synthesizer of the request's route. */
    private fun speechFor(request: VoiceEngineRequest): Speech = when (val route = request.route) {
        is VoiceRoute.Host -> hostSpeech(request, route)
        VoiceRoute.Direct -> directSpeech(request)
    }

    private fun hostSpeech(request: VoiceEngineRequest, route: VoiceRoute.Host): Speech {
        val origin = route.origin
        val acknowledged = {
            origin != null && VoiceEndpointGrant(origin, VoiceEndpointPayload.AUDIO_FOR_TRANSCRIPTION) in request.grants.current().grants
        }
        val transcriber = HostSpeechTranscriber(route.endpoint, acknowledged = acknowledged)
        val partials = request.setup.tuning.livePartialsFor(route.status.baseUrl?.let(::SpeechEndpointUrl))
        return Speech(transcriber, HostSpeechSynthesizer(route.endpoint) { request.session.agentId }, partials) {}
    }

    private fun directSpeech(request: VoiceEngineRequest): Speech {
        val endpoint = request.setup.endpoint
        val url = checkNotNull(endpoint.baseUrl) { "Voice mode started without an endpoint" }
        val engine = httpEngine()
        val client = SpeechEndpointClient(engine, SpeechEndpointConfig(url, request.apiKey))
        val transcriber = SpeechTranscriber.endpoint(EndpointTranscriber(client, request.grants, endpoint))
        val synthesizer = EndpointSpeechSynthesizer(client, request.grants, endpoint, AudioEncoding.WAV)
        return Speech(transcriber, synthesizer, request.setup.livePartials) {
            client.close()
            engine.close()
        }
    }

    /** The ear the setting and the device call for. */
    private fun hearing(request: VoiceEngineRequest, speech: Speech): Hearing {
        val local = audio.localRecognizer()
        val availability = local?.availability(null) ?: LocalSpeechAvailability.UNAVAILABLE
        val preferred = local.preferredBeforeServer(request.setup.listening)
        if (preferred != null) return serverHearing(request, speech, preferred.original, preferred)
        val automatic = request.setup.listening == VoiceListening.AUTOMATIC && local is ServerFirstRecognizer
        val route = if (automatic) ListeningRoute.SERVER else ListeningChoice.resolve(request.setup.listening, availability)
        val fallback = local?.takeIf { automatic && availability.available }
        traceChoice(request, route, availability, fallback)
        if (route == ListeningRoute.SERVER) return serverHearing(request, speech, fallback)
        return localHearing(request, speech, local ?: UnavailableRecognizer, route)
    }

    private fun traceChoice(
        request: VoiceEngineRequest,
        route: ListeningRoute,
        availability: LocalSpeechAvailability,
        fallback: LocalSpeechRecognizer?,
    ) {
        val reason = fallback?.let { request.route.localReason() }
        request.telemetry.event(
            "ear.chosen",
            "route" attr if (reason == null) route.name else ListeningRoute.LOCAL_ONLY.name,
            "reason" attr (reason ?: if (fallback != null) "server_first" else "setting"),
            "setting" attr request.setup.listening.name,
            "availability" attr availability.name,
        )
    }

    internal fun triageHearing(request: VoiceEngineRequest): Hearing {
        val speech = speechFor(request)
        return hearing(request, speech).also { it.releaseSpeech = speech.close }
    }

    private fun serverHearing(
        request: VoiceEngineRequest,
        speech: Speech,
        fallback: LocalSpeechRecognizer?,
        selected: PreparedRecognizer? = null,
    ): Hearing {
        val source = microphone(request)
        val echoCancelled = source.echoCancelled
        // A preferred device ear pauses during replies. Keep the same policy through handover.
        val bargeInByVoice = selected == null && request.setup.bargeInByVoice(echoCancelled)
        val microphone = capture(request, !bargeInByVoice, source)
        val ear = serverEar(request, speech, microphone, halfDuplex = !bargeInByVoice)
        if (fallback == null) return Hearing(CapturingEar(ear, microphone), echoCancelled, bargeInByVoice, null)
        val config = LocalEarConfig(pauseDuringOutput = true, observer = LocalEarTelemetry(request.telemetry))
        (fallback as? PreparedRecognizer)?.attach(microphone)
        val local = LocalVoiceEar(fallback, config = config)
        local.beforePlatformOpen = microphone::releaseMicrophone
        val preferred = selected?.let {
            it.attach(microphone)
            ServerFirstEar.Preferred(it, config, request::audioGranted).also { choice ->
                choice.ear.beforePlatformOpen = microphone::releaseMicrophone
            }
        }
        val switched = ServerFirstEar(ear, local, request.telemetry, request.route.localReason(), preferred)
        return Hearing(CapturingEar(switched, microphone), false, bargeInByVoice, switched.handover)
    }

    /**
     * The local recogniser's ear. It pauses while the app speaks unless the recogniser is
     * echo-cancelled, so speaking interrupts the reply only then; its fallback (Automatic only) is a
     * server ear that keeps that rule, as the loop was configured for it.
     */
    private fun localHearing(
        request: VoiceEngineRequest,
        speech: Speech,
        local: LocalSpeechRecognizer,
        route: ListeningRoute,
    ): Hearing {
        val capture = (local as? PreparedRecognizer)?.let { prepared ->
            val source = microphone(request)
            capture(request, !source.echoCancelled, source).also(prepared::attach)
        }
        val echoCancelled = local.echoCancelled
        val fallback = if (route == ListeningRoute.LOCAL_WITH_FALLBACK) {
            VoiceEarFallback { serverEar(request, speech, capture ?: microphone(request), halfDuplex = !echoCancelled) }
        } else {
            null
        }
        val config = LocalEarConfig(pauseDuringOutput = !echoCancelled, observer = LocalEarTelemetry(request.telemetry))
        val ear = LocalVoiceEar(local, fallback, config)
        if (capture != null) ear.beforePlatformOpen = capture::releaseMicrophone
        return Hearing(capture?.let { CapturingEar(ear, it) } ?: ear, echoCancelled, echoCancelled, ear.handover)
    }

    /**
     * The microphone, reopened when a device goes away and silent while muted: the wake standby's shared
     * one (in its own frame format) when the wake phrase is on, else the platform's.
     */
    @Suppress("UnusedParameter")
    internal fun microphone(request: VoiceEngineRequest): RecoveringFrameSource {
        val standby = wake()
        val shared = standby?.takeIf { it.format == format }
        standby?.earShares(shared != null)
        val source = shared?.earSource() ?: audio.microphone(format)
        return RecoveringFrameSource(source, deviceChanges = audio.deviceChanges())
    }

    private fun serverEar(
        request: VoiceEngineRequest,
        speech: Speech,
        microphone: AudioFrameSource,
        halfDuplex: Boolean,
    ): VadVoiceEar {
        val telemetry = request.telemetry
        val transcriber = TelemetryTranscriber(speech.transcriber, telemetry)
        val policy = request.setup.tuning.turnPolicy(microphone.echoCancelled)
        val partials = LivePartials(enabled = speech.livePartials, settle = LivePartials.DEFAULT_SETTLE)
        val early = EarlyTurns(pause = request.setup.tuning.earlyTurnPause)
        val observer = VoiceEarTelemetry(telemetry)
        val gate = if (halfDuplex) null else bargeInGate(request.setup.tuning)
        val earConfig = VadEarConfig(
            format, policy, observer = observer, halfDuplex = halfDuplex, partials = partials, early = early, bargeInGate = gate,
        )
        return VadVoiceEar(microphone, transcriber, earConfig)
    }

    /**
     * One route's speech: how the ear transcribes, how the mouth synthesises, whether live partials
     * are on, and what to close on release.
     */
    private class Speech(
        val transcriber: SpeechTranscriber,
        val synthesizer: StreamingSpeechSynthesizer,
        val livePartials: Boolean,
        val close: () -> Unit,
    )

    /** One session's ear and what it means for interrupting. */
    internal class Hearing(
        val ear: VoiceEar,
        val echoCancelled: Boolean,
        val bargeInByVoice: Boolean,
        handover: StateFlow<LocalHandoverReason?>?,
    ) {
        val handover: StateFlow<LocalHandoverReason?> = handover ?: MutableStateFlow(null)

        var releaseSpeech: () -> Unit = {}

        /** Releases what the ear holds (a retained capture, a fallback ear). */
        fun close() {
            (ear as? AutoCloseable)?.close()
            releaseSpeech()
        }
    }

    private companion object {
        /** The host serves one synthesis per connection: the next request starts once the current one completes. */
        const val HOST_IN_FLIGHT = 1
        const val DIRECT_IN_FLIGHT = 2
    }
}

private fun VoiceEngineRequest.audioGranted(): Boolean {
    val payload = VoiceEndpointPayload.AUDIO_FOR_TRANSCRIPTION
    val grants = grants.current()
    return when (val target = route) {
        VoiceRoute.Direct -> setup.endpoint.baseUrl?.let { grants.allows(it, payload) } == true
        is VoiceRoute.Host -> target.origin?.let { VoiceEndpointGrant(it, payload) in grants.grants } == true
    }
}

private fun LocalSpeechRecognizer?.preferredBeforeServer(setting: VoiceListening): PreparedRecognizer? {
    if (setting != VoiceListening.AUTOMATIC) return null
    return (this as? PreparedRecognizer)?.takeIf { it.serverDefault }
}

internal fun EndpointVoiceEngineFactory.capture(
    request: VoiceEngineRequest,
    halfDuplex: Boolean,
    source: AudioFrameSource = microphone(request),
) = CaptureSession(source, request.controls.microphoneMuted, halfDuplex, request.controls.muteGeneration) {
    request.telemetry.event("capture.overflow")
}
