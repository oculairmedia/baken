package com.letta.mobile.data.voice.local.nucleus

import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.audio.AudioCapture
import com.letta.mobile.data.voice.audio.AudioChunk
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.local.LocalRecognitionError
import com.letta.mobile.data.voice.local.LocalRecognitionEvent
import com.letta.mobile.data.voice.local.LocalRecognitionRequest
import com.letta.mobile.data.voice.local.LocalSpeechAvailability
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MoonshineRecognitionTest {
    private val microphone = object : AudioCapture {
        override fun capture(format: PcmFormat) = flow {
            assertEquals(PcmFormat(), format)
            emit(AudioChunk(byteArrayOf(1, 2)))
            awaitCancellation()
        }
    }

    @Test
    fun missingModelAndOtherLanguagesLeavePlatformSpeechAvailable() {
        val engine = MoonshineLocalSpeechRecognizer(Path.of("missing"), microphone)
        assertEquals(LocalSpeechAvailability.UNAVAILABLE, engine.availability("en-CA"))
        assertEquals(LocalSpeechAvailability.UNAVAILABLE, engine.availability("fr"))
    }

    @Test
    fun finishClosesPcmAndDrainsFinal() = runBlocking {
        val helper = Helper("READY\n")
        val engine = MoonshineLocalSpeechRecognizer(Path.of("."), microphone) { helper }
        val recognition = engine.open(LocalRecognitionRequest()).recognize()
        val events = withTimeout(5000) {
            recognition.events.onEach { if (it is LocalRecognitionEvent.Partial) recognition.finish() }.toList()
        }
        assertEquals(
            listOf(
                LocalRecognitionEvent.Ready,
                LocalRecognitionEvent.Partial(VoiceText("hello")),
                LocalRecognitionEvent.EndOfSpeech,
                LocalRecognitionEvent.Final(VoiceText("hello there")),
            ),
            events,
        )
        assertTrue(helper.destroyed)
    }

    @Test
    fun startupFailureAndUnexpectedEofReleaseSessionForRetry() = runBlocking {
        var attempts = 0
        val engine = MoonshineLocalSpeechRecognizer(Path.of("."), microphone) {
            if (attempts++ == 0) throw IOException("startup")
            Helper("READY\n").apply { output.close() }
        }
        val session = engine.open(LocalRecognitionRequest())
        repeat(2) {
            val events = withTimeout(5000) { session.recognize().events.toList() }
            assertEquals(LocalRecognitionEvent.Failed(LocalRecognitionError.SERVICE), events.last())
        }
    }

    private class Helper(initial: String) : Process() {
        private val input = PipedInputStream()
        val output = PipedOutputStream(input).apply { write(initial.toByteArray()) }
        var destroyed = false
        private val pcm = object : ByteArrayOutputStream() {
            override fun flush() {
                check(toByteArray().contentEquals(byteArrayOf(1, 2)))
                output.write("PARTIAL\thello\n".toByteArray())
                output.flush()
            }

            override fun close() {
                output.write("FINAL\thello there\n".toByteArray())
                output.close()
            }
        }

        override fun getOutputStream() = pcm
        override fun getInputStream() = input
        override fun getErrorStream() = byteArrayOf().inputStream()
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() {
            destroyed = true
            output.close()
        }
    }
}
