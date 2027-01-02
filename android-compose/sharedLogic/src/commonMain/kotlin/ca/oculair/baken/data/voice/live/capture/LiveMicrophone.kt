package ca.oculair.baken.data.voice.live.capture

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.audio.AudioCapture
import ca.oculair.baken.data.voice.audio.opus.OpusEncoder
import ca.oculair.baken.data.voice.audio.pcm.PcmLevels
import ca.oculair.baken.data.voice.audio.pcm.VoiceAudioException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a [LiveMicrophone]'s output goes. The callbacks run on the capture path and must not block. */
internal class CaptureSink(
    /** Whether the microphone is muted now: silence is sent in place of the audio, so the host's clock keeps running. */
    val muted: StateFlow<Boolean>,
    /** Each block's loudness, 0..1 (0 while muted). */
    val onLevel: (Float) -> Unit,
    /** Each non-empty run of encoded bytes, in order. */
    val send: (ByteArray) -> Unit,
    /** Capture failed, or ended by itself, with the code the call fails with. */
    val onFailed: (VoiceErrorCode, Exception?) -> Unit,
)

/** How a [LiveMicrophone] encodes: a new encoder stream per turn, run on [dispatcher] (a codec may block). */
internal class CaptureEncoding(
    /** Creates one turn's encoder; may throw when the device has no usable codec. */
    val newEncoder: () -> OpusEncoder,
    /** Where encoding runs. */
    val dispatcher: CoroutineDispatcher,
)

/**
 * The microphone of one live call, one encoder stream per turn, created by [encoding] (the first at
 * construction, so a codec that cannot be created fails here). [start] captures in
 * [CaptureFormat.blockSamples] blocks, encodes them and hands
 * each encoded run to the sink. [finish] ends the turn keeping everything captured: the samples
 * short of a block are padded with silence and encoded, then the encoder stream is ended and its
 * tail sent. [stop] ends it discarding what was not encoded yet; [restart] opens the next turn.
 *
 * A block taken from the blocker is encoded and handed on whole even when the turn ends meanwhile:
 * the encoder has consumed it, and its pages cannot be produced again.
 */
internal class LiveMicrophone(
    private val capture: AudioCapture,
    private val format: CaptureFormat,
    private val encoding: CaptureEncoding,
    private val sink: CaptureSink,
) {
    private var encoder = encoding.newEncoder()
    private var blocker = PcmBlocker(format.blockSamples)
    private var job: Job? = null

    /** Captures in [scope] until [stop], [finish], a capture failure or the capture's end. */
    fun start(scope: CoroutineScope) {
        job = scope.launch {
            try {
                sink.muted.collectLatest { muted -> if (muted) streamSilence() else streamCapture() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (expectedFailure: Exception) {
                sink.onFailed(codeOf(expectedFailure), expectedFailure)
            }
        }
    }

    /** Captures until the collection ends or the capture fails; what is held short of a block stays held. */
    private suspend fun streamCapture() {
        capture.capture(format.pcm).collect { chunk -> blocker.append(chunk.bytes, ::encodeCaptured) }
        sink.onFailed(VoiceErrorCode.ENGINE_FAILED, null)
    }

    /**
     * The microphone off: nothing is captured (the device is never opened for this stretch), and
     * silence is sent at the call's own block pace instead, so the host's clock keeps running and
     * the turn it has open does not stall.
     */
    private suspend fun streamSilence() {
        sink.onLevel(0f)
        while (sink.muted.value) {
            delay(1_000L * format.blockSamples / format.pcm.sampleRateHz)
            encode(ShortArray(format.blockSamples))
        }
    }

    /** Stops capturing; what is held short of a block stays held for [finish], or is dropped by [restart]. */
    suspend fun stop() {
        job?.cancelAndJoin()
    }

    /**
     * Stops capturing and ends the turn's encoder stream, sending the samples held short of a block
     * (padded) and the stream's tail. Returns null when the stream ended, else the code the call fails with.
     */
    suspend fun finish(): VoiceErrorCode? {
        stop()
        return try {
            blocker.drain()?.let { encode(silencedIfMuted(it)) }
            val tail = withContext(encoding.dispatcher) { encoder.finish() }
            if (tail.isNotEmpty()) sink.send(tail)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedFailure: Exception) {
            codeOf(expectedFailure)
        }
    }

    /**
     * Opens the next turn in [scope] on a new encoder stream; the previous stream is closed. Returns
     * null once capturing, else the code the call fails with (no encoder could be created).
     */
    fun restart(scope: CoroutineScope): VoiceErrorCode? {
        encoder.close()
        blocker = PcmBlocker(format.blockSamples)
        encoder = try {
            encoding.newEncoder()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedFailure: Exception) {
            return codeOf(expectedFailure)
        }
        start(scope)
        return null
    }

    /** Releases the current encoder. */
    fun close() {
        encoder.close()
    }

    private suspend fun encodeCaptured(block: ShortArray) {
        val samples = silencedIfMuted(block)
        sink.onLevel(if (sink.muted.value) 0f else PcmLevels.level(samples).value)
        encode(samples)
    }

    private fun silencedIfMuted(block: ShortArray): ShortArray = if (sink.muted.value) ShortArray(block.size) else block

    private suspend fun encode(samples: ShortArray) {
        // Encoding and handing on are one step: cancelling the turn waits for it instead of losing its pages.
        withContext(encoding.dispatcher + NonCancellable) {
            val encoded = encoder.encode(samples)
            if (encoded.isNotEmpty()) sink.send(encoded)
        }
    }

    private fun codeOf(failure: Exception): VoiceErrorCode = (failure as? VoiceAudioException)?.code ?: VoiceErrorCode.ENGINE_FAILED
}
