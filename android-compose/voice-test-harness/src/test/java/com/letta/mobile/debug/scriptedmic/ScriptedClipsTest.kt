package com.letta.mobile.debug.scriptedmic

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptedClipsTest {
    private val assets = File("src/debug/assets/${ScriptedClips.ASSET_DIR}")

    private fun wav(
        channels: Int = 1,
        bits: Int = 16,
        format: Int = 1,
        rate: Int = 24_000,
        samples: List<Short> = listOf(1, -2, 3),
    ): ByteArray {
        val little = ByteOrder.LITTLE_ENDIAN
        val data = ByteBuffer.allocate(samples.size * 2).order(little).also { b -> samples.forEach { b.putShort(it) } }.array()
        val out = ByteArrayOutputStream()
        fun int(v: Int) = out.write(ByteBuffer.allocate(4).order(little).putInt(v).array())
        fun short(v: Int) = out.write(ByteBuffer.allocate(2).order(little).putShort(v.toShort()).array())
        out.write("RIFF".toByteArray()); int(36 + data.size); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); int(16); short(format); short(channels); int(rate)
        int(rate * channels * bits / 8); short(channels * bits / 8); short(bits)
        out.write("data".toByteArray()); int(data.size); out.write(data)
        return out.toByteArray()
    }

    @Test
    fun anUnknownNameIsRefusedWithoutOpeningAnything() {
        var opened = 0
        val open: (String) -> InputStream = { opened++; wav().inputStream() }

        listOf("nope", "", "../../etc/passwd", "/sdcard/x.wav", "http://example.com/a.wav", "capital-of-france.wav", "Capital-Of-France")
            .forEach { name -> assertNull(name, ScriptedClips.load(name, open)) }

        assertEquals(0, opened)
    }

    @Test
    fun aListedNameOpensOnlyItsOwnAssetUnderTheClipDirectory() {
        val paths = mutableListOf<String>()

        ScriptedClips.names.forEach { name -> ScriptedClips.load(name) { path -> paths += path; wav().inputStream() } }

        assertEquals(ScriptedClips.names.size, paths.size)
        assertTrue(paths.all { it.startsWith("${ScriptedClips.ASSET_DIR}/") && it.count { c -> c == '/' } == 1 && !it.contains("..") })
    }

    @Test
    fun theBundledClipsExistAreMono16BitAndUnderSixSeconds() {
        assertEquals(setOf("capital-of-france", "code-word-from-chat", "ocean-then-stop"), ScriptedClips.names)
        ScriptedClips.names.forEach { name ->
            val file = File(assets, requireNotNull(ScriptedClips.fileOf(name)))
            assertTrue("$name is bundled", file.isFile)
            val clip = requireNotNull(ScriptedClips.load(name) { file.inputStream() }) { "$name did not load" }
            val seconds = clip.samples.size.toDouble() / clip.sampleRateHz
            assertTrue("$name is $seconds s", seconds > 1.0 && seconds < 6.0)
            assertTrue("$name has speech, not silence", clip.samples.any { kotlin.math.abs(it.toInt()) > 1_000 })
        }
        assertEquals("only the listed clips are bundled", ScriptedClips.files, assets.listFiles().orEmpty().map { it.name }.toSet())
    }

    @Test
    fun theBargeInClipHasATriggeredSecondClipAndTheOthersDoNot() {
        assertEquals("ocean-then-stop-interrupt.wav", ScriptedClips.interruptFileOf("ocean-then-stop"))
        assertNull(ScriptedClips.interruptFileOf("capital-of-france"))
        assertNull(ScriptedClips.interruptFileOf("code-word-from-chat"))
        assertNull(ScriptedClips.interruptFileOf("../ocean-then-stop"))
        val clip = requireNotNull(ScriptedClips.loadInterrupt("ocean-then-stop") { File(assets, it.substringAfter('/')).inputStream() })
        val seconds = clip.samples.size.toDouble() / clip.sampleRateHz
        assertTrue("the interrupt is $seconds s", seconds > 1.0 && seconds < 6.0)
        assertTrue(clip.samples.any { kotlin.math.abs(it.toInt()) > 1_000 })
    }

    @Test
    fun anUnknownNameOrAClipWithoutASecondClipOpensNothingForTheInterrupt() {
        var opened = 0
        val open: (String) -> InputStream = { opened++; wav().inputStream() }

        listOf("nope", "capital-of-france", "code-word-from-chat", "").forEach { assertNull(it, ScriptedClips.loadInterrupt(it, open)) }

        assertEquals(0, opened)
    }

    @Test
    fun theWavReaderDecodesTheSamplesAndTheRate() {
        val clip = WavPcm.parse(wav(rate = 16_000, samples = listOf(1, -2, 3)))

        assertEquals(16_000, clip.sampleRateHz)
        assertEquals(listOf<Short>(1, -2, 3), clip.samples.toList())
    }

    @Test
    fun theWavReaderRefusesWhatTheCaptureFormatCannotUse() {
        assertThrows(IllegalArgumentException::class.java) { WavPcm.parse(wav(channels = 2)) }
        assertThrows(IllegalArgumentException::class.java) { WavPcm.parse(wav(bits = 8)) }
        assertThrows(IllegalArgumentException::class.java) { WavPcm.parse(wav(format = 3)) }
        assertThrows(IllegalArgumentException::class.java) { WavPcm.parse(ByteArray(40)) }
        assertThrows(IllegalArgumentException::class.java) { WavPcm.parse(wav().copyOf(30)) }
        assertFalse(ScriptedClips.names.isEmpty())
    }
}
