package com.letta.mobile.data.voice.duplex.engine

import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.duplex.DuplexCallConfig
import com.letta.mobile.data.voice.duplex.DuplexCallParts
import com.letta.mobile.data.voice.duplex.DuplexConnector
import com.letta.mobile.data.voice.duplex.DuplexPrompt
import com.letta.mobile.data.voice.duplex.DuplexStatus
import com.letta.mobile.data.voice.duplex.ResponderDelegationAnswerer
import com.letta.mobile.data.voice.responder.VoiceChatResponder
import com.letta.mobile.data.voice.session.VoiceAudio
import com.letta.mobile.data.voice.session.VoiceEngineFactory
import com.letta.mobile.data.voice.session.VoiceEngineRequest
import com.letta.mobile.data.voice.session.VoiceEngineSet
import com.letta.mobile.data.voice.session.VoiceSetup
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Voice engines that try Alba duplex first when the person opted in, over the [cascade] engines that
 * are always built and stay the fallback.
 *
 * With the mode off ([VoiceSetup.duplex]), an invalid address, or a platform without a duplex audio
 * port ([VoiceAudio.duplexAudio]: below Android 10, the desktop, the web) it returns the [cascade]
 * engines untouched. Otherwise the session's ear is a [DuplexFirstEar]: it calls the Alba server at
 * the stored address with the persona, a line naming the agent ([agentName]) and an excerpt of the
 * session's conversation as its prompt, and with delegation to the client, so lookups are asked of
 * the session's own agent through the same chat session cascade answers through. The microphone is
 * the platform's voice microphone at 24 kHz (echo-cancelled where the device can) and follows the
 * session's mute. [status] reports the current session's call for the voice card; it resets when the
 * session is released.
 */
class DuplexVoiceEngineFactory(
    private val cascade: VoiceEngineFactory,
    private val audio: VoiceAudio,
    private val connector: DuplexConnector,
    private val agentName: () -> String?,
    private val config: DuplexCallConfig = DuplexCallConfig(),
) : VoiceEngineFactory {
    private val mutableStatus = MutableStateFlow<DuplexStatus?>(null)

    /** The current session's Alba call; null when the session does not use Alba (or there is none). */
    val status: StateFlow<DuplexStatus?> = mutableStatus.asStateFlow()

    override fun listensOnServer(setup: VoiceSetup): Boolean = cascade.listensOnServer(setup)

    override fun create(request: VoiceEngineRequest): VoiceEngineSet {
        val set = cascade.create(request)
        val setup = request.setup.duplex
        val port = audio.duplexAudio()
        if (!setup.duplex || port == null) return set
        val format = AudioFrameFormat(config.micSampleRate, 1, config.micSampleRate / FRAMES_PER_SECOND)
        val parts = {
            val prompt = DuplexPrompt.build(agentName(), request.session.state.value.rows)
            DuplexCallParts(
                connector = connector,
                url = setup.url.forCall(prompt),
                audio = port,
                microphone = request.controls.microphone(audio.microphone(format)),
                answerer = ResponderDelegationAnswerer(VoiceChatResponder(request.session)),
            )
        }
        val ear = DuplexFirstEar(parts, set.engines.ear, mutableStatus, config)
        return VoiceEngineSet(set.engines.copy(ear = ear), set.echoCancelled, set.bargeInByVoice, set.handover) {
            mutableStatus.value = null
            set.release()
        }
    }

    private companion object {
        /** 20 ms microphone frames. */
        const val FRAMES_PER_SECOND = 50
    }
}
