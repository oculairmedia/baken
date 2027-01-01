package ca.oculair.baken.data.voice.audio.desktop

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.audio.line.PcmInputLine
import ca.oculair.baken.data.voice.audio.pcm.StreamingResampler
import ca.oculair.baken.data.voice.audio.pcm.VoiceAudioException

private const val WINDOWS_RATE = 48_000

/** Keep the selected mixer and the caller's mono clock when only the hardware rate is supported. */
internal fun openMicrophone(
    format: AudioFrameFormat,
    windows: Boolean,
    open: (AudioFrameFormat) -> PcmInputLine,
): PcmInputLine {
    try {
        return open(format)
    } catch (failure: VoiceAudioException) {
        if (!windows || failure.code != VoiceErrorCode.UNSUPPORTED_FORMAT) throw failure
        if (format.channels != 1 || format.sampleRateHz >= WINDOWS_RATE) throw failure
    }
    val frames = (format.frameSamples.toLong() * WINDOWS_RATE / format.sampleRateHz).toInt()
    val hardware = format.copy(sampleRateHz = WINDOWS_RATE, frameSamples = frames)
    val converter = StreamingResampler(PcmFormat(WINDOWS_RATE), PcmFormat(format.sampleRateHz))
    return ConvertedInput(open(hardware), converter, frames)
}

private class ConvertedInput(
    private val source: PcmInputLine,
    private val converter: StreamingResampler,
    frames: Int,
) : PcmInputLine by source {
    private val input = ShortArray(frames)
    private var pending = ShortArray(0)
    private var offset = 0

    override fun read(buffer: ShortArray): Int {
        if (offset == pending.size) {
            val count = source.read(input)
            if (count <= 0) return count
            pending = converter.process(if (count == input.size) input else input.copyOf(count))
            offset = 0
        }
        val size = minOf(buffer.size, pending.size - offset)
        pending.copyInto(buffer, 0, offset, offset + size)
        offset += size
        return size
    }
}
