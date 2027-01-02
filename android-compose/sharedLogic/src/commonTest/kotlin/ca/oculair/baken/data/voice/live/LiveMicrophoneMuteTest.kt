package ca.oculair.baken.data.voice.live

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.audio.AudioCapture
import ca.oculair.baken.data.voice.audio.AudioChunk
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.audio.opus.OpusEncoder
import ca.oculair.baken.data.voice.live.capture.CaptureEncoding
import ca.oculair.baken.data.voice.live.capture.CaptureFormat
import ca.oculair.baken.data.voice.live.capture.CaptureSink
import ca.oculair.baken.data.voice.live.capture.LiveMicrophone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An encoder that says what it was given: one byte per block, its first sample. */
private class CountingEncoder : OpusEncoder {
    override fun encode(pcm: ShortArray): ByteArray = byteArrayOf(pcm.first().toByte())
    override fun finish(): ByteArray = ByteArray(0)
    override fun close() = Unit
}

/** A microphone that opens only when collected. */
private class CountingCapture : AudioCapture {
    var opens = 0

    override fun capture(format: PcmFormat): Flow<AudioChunk> = flow {
        opens++
        awaitCancellation()
    }
}

/**
 * A live call's microphone while the microphone switch is off: the device is never opened, and
 * silence keeps the host's clock running; switching on opens the capture once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveMicrophoneMuteTest {
    @Test
    fun theDeviceIsNeverOpenedWhileTheMicrophoneIsOff() = runTest {
        val muted = MutableStateFlow(true)
        val capture = CountingCapture()
        val sent = mutableListOf<Int>()
        val levels = mutableListOf<Float>()
        val failures = mutableListOf<VoiceErrorCode>()
        val microphone = LiveMicrophone(
            capture, CaptureFormat(PcmFormat(24_000), BLOCK),
            CaptureEncoding({ CountingEncoder() }, StandardTestDispatcher(testScheduler)),
            CaptureSink(muted, { levels += it }, { run -> sent += run.first().toInt() }, { code, _ -> failures += code }),
        )
        microphone.start(backgroundScope)
        withTimeout(5_000) { while (sent.size < 2) delay(10) }
        runCurrent()
        assertEquals(0, capture.opens, "the microphone is not opened while it is off")
        assertTrue(sent.all { it == 0 }, "silence is sent, so the host's clock keeps running")
        assertEquals(listOf(0f), levels.distinct(), "the input reads silent")
        muted.value = false
        withTimeout(5_000) { while (capture.opens == 0) delay(10) }
        runCurrent()
        assertEquals(1, capture.opens, "switching on opens the microphone once")
        assertEquals(emptyList(), failures)
        microphone.stop()
    }

    private companion object {
        const val BLOCK = 480
    }
}
