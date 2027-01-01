package ca.oculair.baken.data.voice.session.listening

import ca.oculair.baken.data.voice.CapturedAudioHandle
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.host.HostVoiceReachabilityState
import ca.oculair.baken.data.voice.host.client.VoiceRoute
import ca.oculair.baken.data.voice.local.LocalHandoverReason
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.local.LocalVoiceEar
import ca.oculair.baken.data.voice.session.telemetry.VoiceTelemetry
import ca.oculair.baken.data.voice.session.telemetry.attr
import ca.oculair.baken.data.voice.vad.ear.VadVoiceEar
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach

/** Opt-in from the platform binding; the recognizer remains available for explicit local and fallback. */
internal class ServerFirstRecognizer(local: LocalSpeechRecognizer) : LocalSpeechRecognizer by local

private val offline = setOf(VoiceErrorCode.UNREACHABLE, VoiceErrorCode.UNRESOLVED, VoiceErrorCode.TIMED_OUT)

internal fun VoiceRoute.localReason(): String? {
    val status = (this as? VoiceRoute.Host)?.status ?: return null
    val check = status.reachability
    return when {
        !status.transcription.available -> "no_transcription"
        check.state == HostVoiceReachabilityState.FAILED && check.error?.voiceCode in offline -> "unreachable"
        else -> null
    }
}

/** Local recognition cannot consume captured PCM. Keep the server's retry worker, not its microphone. */
internal class ServerFirstEar(
    private val server: VadVoiceEar,
    private val local: LocalVoiceEar,
    private val telemetry: VoiceTelemetry,
    initialReason: String?,
) : VoiceEar, AutoCloseable {
    val handover = MutableStateFlow<LocalHandoverReason?>(null)
    private val active: VoiceEar get() = if (handover.value == null) server else local

    init {
        initialReason?.let(::switch)
    }

    private fun switch(reason: String) {
        handover.value = LocalHandoverReason.SERVER_UNAVAILABLE
        telemetry.event("server.handover", "reason" attr reason, "toServer" attr false)
    }

    override fun listen(): Flow<VoiceEarEvent> {
        if (active === local) return server.withLocalRetry(local)
        return server.listen().onEach { event ->
            if (event is VoiceEarEvent.Failed && event.error.code in offline) switch(event.error.code.name)
        }
    }

    override fun setOutputActive(active: Boolean) {
        server.setOutputActive(active)
        local.setOutputActive(active)
    }

    override fun commitTurn() = active.commitTurn()
    override fun openFollowUpWindow(): Boolean = active.openFollowUpWindow()
    override fun retry(handle: CapturedAudioHandle): Boolean = server.retry(handle)

    override fun close() {
        server.close()
        local.close()
    }
}
