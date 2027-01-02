package ca.oculair.baken.data.voice.pipeline.factory

import ca.oculair.baken.data.voice.responder.VoiceChatResponder
import ca.oculair.baken.data.voice.FollowUp
import ca.oculair.baken.data.voice.audio.CapturingEar
import ca.oculair.baken.data.voice.local.PreparedRecognizer
import ca.oculair.baken.data.voice.session.capture
import ca.oculair.baken.data.voice.endpoint.MouthOptions
import ca.oculair.baken.data.voice.host.client.turn.HostAgentRef
import ca.oculair.baken.data.voice.host.client.turn.HostConversationRef
import ca.oculair.baken.data.voice.host.client.turn.HostTurnLink
import ca.oculair.baken.data.voice.host.client.turn.HostTurnTarget
import ca.oculair.baken.data.voice.host.client.turn.WakeModelRef
import ca.oculair.baken.data.voice.local.LocalEarConfig
import ca.oculair.baken.data.voice.local.LocalVoiceEar
import ca.oculair.baken.data.voice.loop.MicrophoneHandoff
import ca.oculair.baken.data.voice.loop.VoiceEngines
import ca.oculair.baken.data.voice.pipeline.HostTurns
import ca.oculair.baken.data.voice.pipeline.ServerTriageEar
import ca.oculair.baken.data.voice.pipeline.TriageContext
import ca.oculair.baken.data.voice.pipeline.TriageResponder
import ca.oculair.baken.data.voice.pipeline.VoiceHostMouth
import ca.oculair.baken.data.voice.session.choice.SharedEarMicrophone
import ca.oculair.baken.data.voice.host.client.VoiceRoute
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.session.listening.serverDefault
import ca.oculair.baken.data.voice.session.VoiceListening
import ca.oculair.baken.data.voice.session.EndpointVoiceEngineFactory
import ca.oculair.baken.data.voice.audio.port.VoiceAudio
import ca.oculair.baken.data.voice.session.VoiceEngineFactory
import ca.oculair.baken.data.voice.session.VoiceEngineRequest
import ca.oculair.baken.data.voice.session.VoiceEngineSet
import ca.oculair.baken.data.voice.session.VoiceSetup
import ca.oculair.baken.data.voice.session.choice.VoicePipeline
import ca.oculair.baken.data.voice.session.telemetry.LocalEarTelemetry
import ca.oculair.baken.data.voice.session.telemetry.TelemetryMouth
import ca.oculair.baken.data.voice.session.telemetry.TelemetryPlayer
import ca.oculair.baken.data.voice.session.telemetry.attr

/**
 * What the host-triage pipeline needs from the app: the host's turn link, and whether it serves the
 * contract right now. Null link means there is no connected host.
 */
fun interface HostTurnAccess {
    /** The host's turn link, or null when no host serving the voice-endpoint v2 contract is connected. */
    fun link(): HostTurnLink?
}

/**
 * The engine factory behind the existing voice settings: the person's [VoicePipeline] picks the
 * engines the one voice loop runs on.
 *
 * - [VoicePipeline.CASCADE] (default), and any session that cannot run the host pipeline (no host
 *   serving the v2 contract, no recogniser on this device), builds exactly what [cascade] builds.
 * - [VoicePipeline.HOST_TRIAGE] builds the pipeline's engines: the device's own recogniser
 *   ([LocalVoiceEar], paused while the app speaks unless it is echo-cancelled) wrapped by a
 *   [ServerTriageEar] that sends each turn's words to the host, a [TriageResponder] that follows the
 *   host's turn, and a [VoiceHostMouth] that plays the speech the host streamed with it through the
 *   app's own speaker, or, where the device has a voice of its own and the host sends no speech, reads the
 *   host's words in it. One [HostTurns] ties the three to one stream per turn. The session's chat
 *   session still anchors the conversation: the turn goes to its agent and, when it is open, its
 *   conversation. A wake phrase that started the session names its model, and the host resolves the agent.
 *
 * [standby], when the wake word is on, hands the session's ear the wake-word listener's microphone
 * from the hit's position on; the engines it builds report it through [VoiceEngines.handoff].
 */
class HostTriageEngineFactory(
    private val cascade: EndpointVoiceEngineFactory,
    private val audio: VoiceAudio,
    private val host: HostTurnAccess,
    private val standby: () -> SharedEarMicrophone? = { null },
    /** The model of the wake phrase that started the running session (the host resolves its agent); null when none did. */
    override val wakeActivations: ca.oculair.baken.data.voice.session.choice.WakeActivations? = null,
    private val wakeModel: () -> WakeModelRef? = { null },
) : VoiceEngineFactory {
    override val deviceSpeech get() = cascade.deviceSpeech
    override val liveCalls get() = cascade.liveCalls

    override fun create(request: VoiceEngineRequest): VoiceEngineSet {
        if (request.onDevice) return cascade.create(request)
        val wanted = request.setup.pipeline == VoicePipeline.HOST_TRIAGE
        val link = host.link()
        // The device's recogniser, when it can transcribe now.
        val local = audio.localRecognizer()?.takeIf { it.availability(null).available }
        if (!wanted || link == null) return cascade.create(request)
        if (local == null) return cascade.create(request)
        // The recogniser opens a capture of its own: the wake listener lets go of the device completely first.
        standby()?.earShares(false)
        val telemetry = request.telemetry
        telemetry.event("pipeline.chosen", "pipeline" attr VoicePipeline.HOST_TRIAGE.name)
        val turns = HostTurns(link, request.scope)
        val context = contextOf(request, wakeModel)
        val hearing = hearing(request, local)
        val ear = ServerTriageEar(
            hearing.ear, turns, context, afterAnswer = { if (wakeModel() != null) FollowUp.WINDOW else FollowUp.LOOP_MODE },
        )
        val speaker = request.controls.speaker(TelemetryPlayer(audio.speaker(request.scope), telemetry))
        // The device's voice, for a host that sends its replies as words only; null where the platform has none.
        val deviceSpeech = audio.openSpeech(request.scope)
        val options = MouthOptions(maxInFlight = 1, prefetch = 1, speed = request.controls::speed)
        val mouth = TelemetryMouth(VoiceHostMouth(turns, speaker, request.scope, options, deviceSpeech), telemetry)
        val typed = VoiceChatResponder(request.session).typedOnly()
        val responder = TriageResponder(turns, context, incoming = typed)
        val engines = VoiceEngines(ear, responder, mouth, standby() ?: MicrophoneHandoff.None)
        return VoiceEngineSet(engines, hearing.echoCancelled, hearing.bargeInByVoice, hearing.handover, usesHostDevice = true) {
            hearing.close()
            deviceSpeech?.close()
        }
    }

    private fun hearing(request: VoiceEngineRequest, local: LocalSpeechRecognizer): EndpointVoiceEngineFactory.Hearing {
        if (local.serverDefault && request.setup.listening != VoiceListening.LOCAL) return cascade.triageHearing(request)
        val capture = (local as? PreparedRecognizer)?.let { prepared ->
            val source = cascade.microphone(request)
            cascade.capture(request, !source.echoCancelled, source).also(prepared::attach)
        }
        val observer = LocalEarTelemetry(request.telemetry)
        val ear = LocalVoiceEar(local, null, LocalEarConfig(pauseDuringOutput = !local.echoCancelled, observer = observer))
        request.telemetry.event("ear.chosen", "route" attr "LOCAL_ONLY", "reason" attr "triage")
        if (capture != null) ear.beforePlatformOpen = capture::releaseMicrophone
        val listening = capture?.let { CapturingEar(ear, it) } ?: ear
        return EndpointVoiceEngineFactory.Hearing(listening, local.echoCancelled, local.echoCancelled, ear.handover)
    }

    private fun localTriage(setup: VoiceSetup): Boolean =
        setup.pipeline == VoicePipeline.HOST_TRIAGE && host.link() != null && !audio.localRecognizer().serverDefault

    override fun listensOnServer(setup: VoiceSetup): Boolean = !localTriage(setup) && cascade.listensOnServer(setup)

    override fun listensOnServer(setup: VoiceSetup, route: VoiceRoute): Boolean =
        !localTriage(setup) && cascade.listensOnServer(setup, route)

    /** Target the wake phrase model, then the focused agent, then the primary agent. */
    private fun contextOf(
        request: VoiceEngineRequest,
        wakeModel: () -> WakeModelRef?,
    ): TriageContext = TriageContext.of(intent = request::nextDeviceIntent, selected = request::deviceSelected) {
        val wake = wakeModel()
        val agent = request.session.focusedAgentId?.takeIf { it.isNotBlank() }
        when {
            wake != null -> HostTurnTarget.Wake(wake)
            agent != null -> HostTurnTarget.Agent(
                HostAgentRef(agent), request.session.state.value.conversation?.let { HostConversationRef(it.value) },
            )
            else -> HostTurnTarget.Primary
        }
    }
}
