package ca.oculair.baken.data.voice.audio.desktop

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.line.PcmInputLine
import ca.oculair.baken.data.voice.audio.pcm.VoiceAudioException

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WindowsInputTest {
    private val live = AudioFrameFormat(24_000, 1, 480)

    @Test
    fun unsupportedLiveRateRetriesAndPreservesRemainderAcrossShortReads() {
        val source = object : PcmInputLine {
            var reads = 0
            override fun read(buffer: ShortArray): Int {
                reads++
                buffer.fill(1000)
                return buffer.size
            }
            override fun stop() = Unit
            override fun release() = Unit
        }
        val line = openMicrophone(live, true) { format ->
            if (format == live) throw VoiceAudioException(VoiceErrorCode.UNSUPPORTED_FORMAT)
            assertEquals(AudioFrameFormat(48_000, 1, 960), format)
            source
        }
        val buffer = ShortArray(200)
        assertEquals(200, line.read(buffer))
        assertEquals(200, line.read(buffer))
        assertTrue(buffer.all { it in 990..1010 })
        assertEquals(1, source.reads)
        assertTrue(line.read(buffer) in 1..80)
    }

    @Test
    fun otherPlatformsAndPermissionFailuresNeverRetry() {
        for (windows in listOf(false, true)) {
            val code = if (windows) VoiceErrorCode.PERMISSION_REQUIRED else VoiceErrorCode.UNSUPPORTED_FORMAT
            val failure = assertFailsWith<VoiceAudioException> {
                openMicrophone(live, windows) {
                    assertEquals(live, it)
                    throw VoiceAudioException(code)
                }
            }
            assertEquals(code, failure.code)
        }
    }
}
