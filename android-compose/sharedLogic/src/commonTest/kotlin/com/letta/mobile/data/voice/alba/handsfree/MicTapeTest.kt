package com.letta.mobile.data.voice.alba.handsfree

import com.letta.mobile.data.voice.alba.handsfree.driver.MicTape
import com.letta.mobile.data.voice.audio.pcm.WavCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The microphone tape: pre-roll, the 24 kHz capture, partial slices and trimming. */
class MicTapeTest {
    private val micRate = 16_000

    private fun tape() = MicTape(micRate)

    private fun MicTape.feed(ms: Int, value: Short = 1000) = repeat(ms / 80) { append(ShortArray(micRate * 80 / 1000) { value }) }

    private fun approx(expected: Int, actual: Int, slack: Int = 80) = assertTrue(kotlin.math.abs(expected - actual) <= slack, "expected about $expected, got $actual")

    @Test
    fun aCaptureStartsWithTheRequestedPrerollAt24Kilohertz() {
        val tape = tape()
        tape.feed(1_000)
        tape.startCapture(prerollMs = 400)
        val all = assertNotNull(tape.finishCapture(trimMs = 0))
        approx(24_000 * 400 / 1000, all.size)
    }

    @Test
    fun theCaptureKeepsGrowingWithFreshFrames() {
        val tape = tape()
        tape.feed(400)
        tape.startCapture(prerollMs = 0)
        tape.feed(800)
        approx(24_000 * 800 / 1000, assertNotNull(tape.finishCapture(0)).size)
    }

    @Test
    fun trailingSilenceIsTrimmedFromTheUpload() {
        val tape = tape()
        tape.startCapture(0)
        tape.feed(1_600)
        val trimmed = assertNotNull(tape.finishCapture(trimMs = 550))
        approx(24_000 * 1_050 / 1000, trimmed.size)
    }

    @Test
    fun partialsCarryOnlyAudioNotSentBeforeAsLittleEndianBytes() {
        val tape = tape()
        tape.startCapture(0)
        tape.feed(800)
        val first = tape.takePartial()
        tape.feed(400)
        val second = tape.takePartial()
        approx(24_000 * 800 / 1000 * 2, first.size, slack = 400)
        approx(24_000 * 400 / 1000 * 2, second.size, slack = 400)
        assertEquals(0, tape.takePartial().size)
        assertEquals(0, first.size % 2)
    }

    @Test
    fun withoutACaptureThereIsNothingToTake() {
        val tape = tape()
        tape.feed(400)
        assertEquals(0, tape.takePartial().size)
        assertEquals(null, tape.finishCapture(0))
    }

    @Test
    fun aDiscardedCaptureIsGone() {
        val tape = tape()
        tape.startCapture(0)
        tape.feed(400)
        tape.discardCapture()
        assertEquals(null, tape.finishCapture(0))
    }

    @Test
    fun theRingKeepsOnlyTheLastTwentySeconds() {
        val tape = tape()
        tape.feed(30_000, value = 10)
        tape.feed(1_000, value = 20)
        val last = tape.lastAt24k(ms = 25_000)
        approx(24_000 * 20_000 / 1000, last.size, slack = 24_000)
        assertEquals(20, last.last().toInt())
    }

    @Test
    fun theLastUtteranceIsTheNewestAudio() {
        val tape = tape()
        tape.feed(2_000, value = 5)
        tape.feed(800, value = 9)
        val last = tape.lastAt24k(ms = 800)
        approx(24_000 * 800 / 1000, last.size)
        assertTrue(last.takeLast(100).all { it.toInt() == 9 })
    }

    @Test
    fun theWavIsACanonicalMono24KilohertzFile() {
        val wav = MicTape.wav(ShortArray(240) { it.toShort() })
        val parsed = WavCodec.parse(wav)
        assertEquals(44 + 480, wav.size)
        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
        val decoded = parsed as com.letta.mobile.data.voice.audio.pcm.WavParse.Decoded
        assertEquals(24_000, decoded.audio.format.sampleRateHz)
        assertEquals(240, decoded.audio.frames)
    }

    @Test
    fun littleEndianBytesAreLowByteFirst() {
        assertEquals(listOf<Byte>(0x34, 0x12, 0xFF.toByte(), 0xFF.toByte()), MicTape.littleEndian(shortArrayOf(0x1234, -1)).toList())
    }
}
