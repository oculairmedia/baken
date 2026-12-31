package ca.oculair.baken.data.voice.pipeline

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceTurnRef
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
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlin.concurrent.Volatile

/**
 * The host's words as the voice loop's synthesiser, in the host's voice or the [device]'s.
 *
 * With no [device] voice, the audio of a segment is the audio the host streamed for that sentence of its turn
 * ([HostTurns.speech]), played as it arrives, and a segment of no host turn fails as SYNTHESIS_FAILED, which the
 * mouth reports for that segment (the loop then says it could not speak it).
 *
 * With one, the device speaks for a host that has sent no speech in this session, starting each sentence as soon as its
 * words are there rather than waiting to learn whether audio follows. Once the host has been heard to speak
 * ([HostTurns.hostSpeaks]) its voice is used from the next turn on, so one answer never changes voice because the
 * host's audio arrived late. A sentence such a host then sends no audio for, and a segment of no host turn, are the
 * device's to say. The words are always the host's: the device only reads them.
 */
private class HostTurnSpeech(
    private val turns: HostTurns,
    private val device: StreamingSpeechSynthesizer?,
) : StreamingSpeechSynthesizer {
    /** The latest turn the device began to speak: it keeps that turn to the end. */
    @Volatile
    private var deviceTurn: VoiceTurnRef? = null

    override fun stream(text: VoiceText, speed: SpeechSpeed): Flow<PcmChunk> = device?.stream(text, speed) ?: failing()

    override fun stream(text: VoiceText, speed: SpeechSpeed, tone: ToneCue?): Flow<PcmChunk> = stream(text, speed)

    override fun stream(segment: SpeechSegment, speed: SpeechSpeed): Flow<PcmChunk> {
        val turn = segment.turn
        if (device == null) return turn?.let { turns.speech(it, segment.text) } ?: failing()
        val host = turn?.takeUnless(::isDevices)?.let { turns.speech(it, segment.text) }
        return if (host == null) device.stream(segment, speed) else host.orElse { device.stream(segment, speed) }
    }

    /** Whether the device speaks [turn], settled by its first sentence. */
    private fun isDevices(turn: VoiceTurnRef): Boolean {
        if (turn == deviceTurn) return true
        if (turns.hostSpeaks) return false
        deviceTurn = turn
        return true
    }

    /** This speech, or [other]'s when it ends without any. */
    private fun Flow<PcmChunk>.orElse(other: () -> Flow<PcmChunk>): Flow<PcmChunk> = flow {
        var spoken = false
        collect { chunk ->
            spoken = true
            emit(chunk)
        }
        if (!spoken) emitAll(other())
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
 *
 * [device] is this device's own voice, when it has one, for a host that sends words without speech.
 */
internal class VoiceHostMouth(
    turns: HostTurns,
    player: AudioPlayer,
    scope: CoroutineScope,
    options: MouthOptions = MouthOptions.SEQUENTIAL,
    device: StreamingSpeechSynthesizer? = null,
) : VoiceMouth {
    private val inner = EndpointVoiceMouth(HostTurnSpeech(turns, device), player, scope, options)

    override val events: Flow<VoiceMouthEvent> = inner.events

    override fun speak(segment: SpeechSegment) = inner.speak(segment)

    override fun flush() = inner.flush()

    override suspend fun stop() = inner.stop()
}
