package ca.oculair.baken.data.voice.pipeline

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.endpoint.EndpointVoiceMouth
import ca.oculair.baken.data.voice.endpoint.MouthOptions
import ca.oculair.baken.data.voice.endpoint.SpeechEndpointException
import ca.oculair.baken.data.voice.endpoint.SpeechOperation
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import ca.oculair.baken.data.voice.endpoint.StreamingSpeechSynthesizer
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.VoiceMouth
import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import ca.oculair.baken.data.voice.tone.ToneCue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * The host's speech as the voice loop's synthesiser: the audio of a segment is the audio the host
 * streamed for that sentence of its turn ([HostTurns.speech]), played as it arrives. A segment
 * of no host turn, or one the host sent no audio for, fails as SYNTHESIS_FAILED, which the mouth
 * reports for that segment (the loop then says it could not speak it): the host speaks every
 * sentence it asks to be said, and the client never voices words itself.
 */
private class HostTurnSpeech(private val turns: HostTurns) : StreamingSpeechSynthesizer {
    override fun stream(text: VoiceText, speed: SpeechSpeed): Flow<PcmChunk> = failing()

    override fun stream(text: VoiceText, speed: SpeechSpeed, tone: ToneCue?): Flow<PcmChunk> = stream(text, speed)

    override fun stream(segment: SpeechSegment, speed: SpeechSpeed): Flow<PcmChunk> {
        val turn = segment.turn ?: return failing()
        return turns.speech(turn, segment.text) ?: failing()
    }

    private fun failing(): Flow<PcmChunk> = flow { throw SpeechEndpointException(SpeechOperation.SPEECH, VoiceErrorCode.SYNTHESIS_FAILED) }
}

/**
 * The mouth of the hands-free pipeline: plays the speech the voice host streamed with its turn
 * through the app's own [AudioPlayer], with the same queueing, ordering, stop and failure behaviour
 * as every other streaming mouth ([EndpointVoiceMouth]): playback of a segment starts with its first
 * audio, a stop cuts playback, and a failed segment drops the rest of the queue. The host streams a
 * turn's sentences one after another, so segments are played in order with one ahead
 * ([MouthOptions.SEQUENTIAL]). The audio is the host's, already on its way: stopping a segment
 * only stops playing it, and the turn itself is stopped through the responder.
 */
internal class VoiceHostMouth(
    turns: HostTurns,
    player: AudioPlayer,
    scope: CoroutineScope,
    options: MouthOptions = MouthOptions.SEQUENTIAL,
) : VoiceMouth {
    private val inner = EndpointVoiceMouth(HostTurnSpeech(turns), player, scope, options)

    override val events: Flow<VoiceMouthEvent> = inner.events

    override fun speak(segment: SpeechSegment) = inner.speak(segment)

    override fun flush() = inner.flush()

    override suspend fun stop() = inner.stop()
}
