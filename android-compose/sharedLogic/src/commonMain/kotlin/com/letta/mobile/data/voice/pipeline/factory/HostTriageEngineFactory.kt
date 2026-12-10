package com.letta.mobile.data.voice.pipeline.factory

import com.letta.mobile.data.voice.FollowUp
import com.letta.mobile.data.voice.endpoint.MouthOptions
import com.letta.mobile.data.voice.host.client.turn.HostAgentRef
import com.letta.mobile.data.voice.host.client.turn.HostConversationRef
import com.letta.mobile.data.voice.host.client.turn.HostTurnLink
import com.letta.mobile.data.voice.host.client.turn.HostTurnTarget
import com.letta.mobile.data.voice.host.client.turn.WakeModelRef
import com.letta.mobile.data.voice.local.LocalEarConfig
import com.letta.mobile.data.voice.local.LocalVoiceEar
import com.letta.mobile.data.voice.loop.MicrophoneHandoff
import com.letta.mobile.data.voice.loop.VoiceEngines
import com.letta.mobile.data.voice.pipeline.HostTurns
import com.letta.mobile.data.voice.pipeline.ServerTriageEar
import com.letta.mobile.data.voice.pipeline.TriageContext
import com.letta.mobile.data.voice.pipeline.TriageResponder
import com.letta.mobile.data.voice.pipeline.VoiceHostMouth
import com.letta.mobile.data.voice.session.choice.SharedEarMicrophone
import com.letta.mobile.data.voice.session.EndpointVoiceEngineFactory
import com.letta.mobile.data.voice.audio.port.VoiceAudio
import com.letta.mobile.data.voice.session.VoiceEngineFactory
import com.letta.mobile.data.voice.session.VoiceEngineRequest
import com.letta.mobile.data.voice.session.VoiceEngineSet
import com.letta.mobile.data.voice.session.VoiceSetup
import com.letta.mobile.data.voice.session.choice.VoicePipeline
import com.letta.mobile.data.voice.session.telemetry.LocalEarTelemetry
import com.letta.mobile.data.voice.session.telemetry.TelemetryMouth
import com.letta.mobile.data.voice.session.telemetry.TelemetryPlayer
import com.letta.mobile.data.voice.session.telemetry.attr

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
 *   app's own speaker. One [HostTurns] ties the three to one stream per turn. The session's chat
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
    override val wakeActivations: com.letta.mobile.data.voice.session.choice.WakeActivations? = null,
    private val wakeModel: () -> WakeModelRef? = { null },
) : VoiceEngineFactory {
    override val liveCalls get() = cascade.liveCalls

    override fun create(request: VoiceEngineRequest): VoiceEngineSet {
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
        val localEar = LocalVoiceEar(
            local, null, LocalEarConfig(pauseDuringOutput = !local.echoCancelled, observer = LocalEarTelemetry(telemetry)),
        )
        val ear = ServerTriageEar(
            localEar, turns, context, afterAnswer = { if (wakeModel() != null) FollowUp.WINDOW else FollowUp.LOOP_MODE },
        )
        val speaker = request.controls.speaker(TelemetryPlayer(audio.speaker(request.scope), telemetry))
        val mouth = TelemetryMouth(VoiceHostMouth(turns, speaker, request.scope, MouthOptions.SEQUENTIAL), telemetry)
        val engines = VoiceEngines(ear, TriageResponder(turns, context), mouth, standby() ?: MicrophoneHandoff.None)
        val echoCancelled = local.echoCancelled
        return VoiceEngineSet(engines, echoCancelled, echoCancelled, localEar.handover, usesHostDevice = true) { localEar.close() }
    }

    override fun listensOnServer(setup: VoiceSetup): Boolean =
        if (setup.pipeline == VoicePipeline.HOST_TRIAGE && host.link() != null) false else cascade.listensOnServer(setup)

    /** The turn's target: the wake phrase's model when one started the session, else the agent of the chat in focus, else the primary agent. */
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
