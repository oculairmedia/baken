package com.letta.mobile.data.voice.pipeline

import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.endpoint.EndpointVoiceMouth
import com.letta.mobile.data.voice.endpoint.MouthOptions
import com.letta.mobile.data.voice.endpoint.SpeechEndpointException
import com.letta.mobile.data.voice.endpoint.SpeechOperation
import com.letta.mobile.data.voice.endpoint.SpeechSpeed
import com.letta.mobile.data.voice.endpoint.StreamingSpeechSynthesizer
import com.letta.mobile.data.voice.engine.SpeechSegment
import com.letta.mobile.data.voice.engine.VoiceMouth
import com.letta.mobile.data.voice.engine.VoiceMouthEvent
import com.letta.mobile.data.voice.host.HostVoiceException
import com.letta.mobile.data.voice.host.client.HostSpeechLink
import com.letta.mobile.data.voice.host.client.HostSpeechRequest
import com.letta.mobile.data.voice.host.client.VoiceAgentId
import com.letta.mobile.data.voice.tone.ToneCue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

/**
 * Speech the voice host streams back, as the voice loop's synthesiser: each segment is requested
 * from the host ([HostSpeechLink]), which speaks it in the voice of the agent it names, and
 * the PCM is emitted while it arrives. A host failure becomes the [SpeechEndpointException] the mouth
 * reads its voice code from. Nothing is cached or warmed: the request rides the host connection that
 * is already open.
 */
class VoiceHostSynthesizer(
    private val link: HostSpeechLink,
    /** The agent speaking, read when each request starts so it follows the page; null speaks in the host's default voice. */
    private val agent: () -> VoiceAgentId? = { null },
) : StreamingSpeechSynthesizer {
    override fun stream(text: VoiceText, speed: SpeechSpeed): Flow<PcmChunk> = stream(text, speed, null)

    override fun stream(text: VoiceText, speed: SpeechSpeed, tone: ToneCue?): Flow<PcmChunk> =
        link.speech(HostSpeechRequest(text = text, tone = tone, agent = agent(), speed = speed)).catch { failure ->
            throw if (failure is HostVoiceException) SpeechEndpointException(SpeechOperation.SPEECH, failure.code.voiceCode) else failure
        }
}

/**
 * The mouth of the hands-free pipeline: plays the speech the voice host streams through the app's
 * own [AudioPlayer], with the same queueing, ordering, stop and failure behaviour as every other
 * streaming mouth ([EndpointVoiceMouth]): playback of a segment starts with its first audio, a
 * stop cuts playback and closes the request in flight, and a failed segment drops the rest of the
 * queue. The host serves one speech request at a time per connection, so requests go one after
 * another, one segment ahead ([MouthOptions.SEQUENTIAL]).
 */
class VoiceHostMouth(
    link: HostSpeechLink,
    player: AudioPlayer,
    scope: CoroutineScope,
    agent: () -> VoiceAgentId? = { null },
    options: MouthOptions = MouthOptions.SEQUENTIAL,
) : VoiceMouth {
    private val inner = EndpointVoiceMouth(VoiceHostSynthesizer(link, agent), player, scope, options)

    override val events: Flow<VoiceMouthEvent> = inner.events

    override fun speak(segment: SpeechSegment) = inner.speak(segment)

    override fun flush() = inner.flush()

    override suspend fun stop() = inner.stop()
}
