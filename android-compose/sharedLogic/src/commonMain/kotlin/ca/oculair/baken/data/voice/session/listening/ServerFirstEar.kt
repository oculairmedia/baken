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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import ca.oculair.baken.data.voice.local.PreparedRecognizer
import ca.oculair.baken.data.voice.local.LocalEarConfig

/** Opt-in from the platform binding; the recognizer remains available for explicit local and fallback. */
internal class ServerFirstRecognizer(local: LocalSpeechRecognizer) : LocalSpeechRecognizer by local

internal val LocalSpeechRecognizer?.serverDefault: Boolean
    get() = this is ServerFirstRecognizer || (this as? PreparedRecognizer)?.original is ServerFirstRecognizer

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
    private val initialReason: String?,
    private val preferred: Preferred? = null,
) : VoiceEar, AutoCloseable {
    val handover = MutableStateFlow<LocalHandoverReason?>(null)
    private val active: VoiceEar get() = when (handover.value) {
        null -> preferred?.ear ?: server
        LocalHandoverReason.UNAVAILABLE -> server
        else -> local
    }

    /** Probe before any capture. Only a failed open can activate the default route. */
    class Preferred(val recognizer: PreparedRecognizer, config: LocalEarConfig, val audioGranted: () -> Boolean) {
        val ear = LocalVoiceEar(recognizer, config = config)
    }

    init {
        if (preferred == null) initialReason?.let(::switch)
    }

    private fun switch(reason: String) {
        handover.value = LocalHandoverReason.SERVER_UNAVAILABLE
        telemetry.event("server.handover", "reason" attr reason, "toServer" attr false)
    }

    private suspend fun choose(selection: Preferred) {
        if (selection.recognizer.start { telemetry.event("local.loaded", "loadMs" attr it) }) return
        when {
            initialReason != null -> switch(initialReason)
            !selection.audioGranted() -> handover.value = LocalHandoverReason.ENGINE_UNAVAILABLE
            else -> handover.value = LocalHandoverReason.UNAVAILABLE
        }
    }

    override fun listen(): Flow<VoiceEarEvent> = flow {
        if (preferred != null && handover.value == null) choose(preferred)
        emitAll(when (val ear = active) {
            local -> server.withLocalRetry(local)
            server -> monitoredServer()
            else -> ear.listen()
        })
    }

    private fun monitoredServer() = server.listen().onEach { event ->
        if (event is VoiceEarEvent.Failed && event.error.code in offline) switch(event.error.code.name)
    }

    override fun setOutputActive(active: Boolean) {
        preferred?.ear?.setOutputActive(active)
        server.setOutputActive(active)
        local.setOutputActive(active)
    }

    override fun commitTurn() = active.commitTurn()
    override fun openFollowUpWindow(): Boolean = active.openFollowUpWindow()
    override fun retry(handle: CapturedAudioHandle): Boolean = server.retry(handle)

    override fun close() {
        preferred?.ear?.close()
        server.close()
        local.close()
    }
}
