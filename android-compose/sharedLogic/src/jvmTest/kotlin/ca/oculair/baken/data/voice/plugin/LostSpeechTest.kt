package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Role
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest
import ca.oculair.baken.data.voice.plugin.manifest.Weight

import ca.oculair.baken.data.voice.plugin.runtime.Frame

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.audio.CaptureSession
import ca.oculair.baken.data.voice.audio.CapturingEar
import ca.oculair.baken.data.voice.audio.SamplePosition
import ca.oculair.baken.data.voice.audio.pcm.WavCodec
import ca.oculair.baken.data.voice.audio.pcm.WavParse
import ca.oculair.baken.data.voice.endpoint.SpeechTranscript
import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.local.LocalVoiceEar
import ca.oculair.baken.data.voice.vad.ear.VadEarConfig
import ca.oculair.baken.data.voice.vad.ear.VadVoiceEar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LostSpeechTest {
    private enum class Route { DEVICE, SERVER, FAILOVER }

    private class Probe : AudioFrameSource, BatchDecoder {
        override val format = AudioFrameFormat()
        val bus = MutableSharedFlow<AudioFrame>()
        override fun frames() = bus
        override val liveWords = false
        val received = mutableListOf<Int>()
        val text = VoiceText("hello there")
        override fun close() = Unit

        override fun submit(samples: ShortArray): CompletableDeferred<VoiceText?> {
            record(samples)
            return CompletableDeferred(text)
        }

        fun record(samples: ShortArray) {
            for (i in samples.indices step 512) received.add(samples[i].toInt() and 511)
        }

        fun server(input: AudioFrameSource) = VadVoiceEar(input, { audio, _ ->
            record((WavCodec.parse(audio.bytes) as WavParse.Decoded).audio.samples)
            SpeechTranscript(text)
        }, VadEarConfig(halfDuplex = true))

        fun device(input: AudioFrameSource): VoiceEar {
            val engine = SpeechManifest("test", "1", Role.LISTENING, "test", "test", listOf("en"),
                listOf(Weight("test", 1, "0".repeat(64))))
            val frames = { input.frames().map { Frame(it.samples) } }
            return LocalVoiceEar(PluginRecognizer(engine, frames, batch = { this }) { _, _ -> error("batch") })
        }

        fun ear(route: Route): VoiceEar {
            val input = CaptureSession(this, MutableStateFlow(false), true) { error("overflow") }
            val target = if (route == Route.DEVICE) device(input) else server(input)
            val delayed = object : VoiceEar by target {
                override fun listen() = flow {
                    if (route != Route.SERVER) delay(1700)
                    emitAll(target.listen())
                }
            }
            return CapturingEar(delayed, input)
        }
    }

    internal class Timeline(val offset: Int, val reply: Boolean, val second: Boolean) {
        var ready: Long? = null
        var final: Long? = null
        val spoken = mutableSetOf<Int>()
        var end = 0L
        val anchor get() = when {
            reply -> 3072L
            second -> 3072L
            offset < 0 -> 0L
            else -> ready ?: 100000L
        }

        private val delayMs get() = when (offset) {
            -1 -> 0
            0 -> 32
            else -> kotlin.math.abs(offset)
        }

        fun frame(id: Int, now: Long): AudioFrame {
            if (offset == 0 && ready == null) return AudioFrame(ShortArray(512), SamplePosition(id * 512L))
            val start = anchor + delayMs
            val samples = ShortArray(512)
            val prior = second && now in 2048L until 3072L
            if (now in start until start + 2048 || prior) {
                spoken.add(id)
                end = now + 32
                val amplitude = if (spoken.size % 12 in 1..6) 512 else 16000
                for (i in samples.indices) samples[i] = (((amplitude * sin(i * 0.12)).toInt() and -512) or id).toShort()
            }
            return AudioFrame(samples, SamplePosition(id * 512L))
        }
    }

    private fun measure(route: Route, line: Timeline) = runTest {
        val probe = Probe()
        val ear = probe.ear(route)
        val listen = launch {
            ear.listen().collect {
                if (it == VoiceEarEvent.ListeningStarted && line.ready == null) line.ready = currentTime
                if (it is VoiceEarEvent.EndOfTurn && it.utterance.text == probe.text) line.final = currentTime
            }
        }
        runCurrent()
        repeat(280) { index ->
            if (line.reply) ear.setOutputActive(currentTime in 2048L until 3072L)
            probe.bus.emit(line.frame(index + 1, currentTime))
            advanceTimeBy(32)
            runCurrent()
        }
        listen.cancelAndJoin()
        val lost = (line.spoken - probe.received.toSet()).size * 32
        val repeated = probe.received.filter { it in line.spoken }.groupingBy { it }.eachCount().values.sumOf { it - 1 } * 32
        val latency = line.final?.minus(line.end)
        println("$route ${line.offset} $lost $repeated ${line.ready} $latency")
        assertEquals(0L, line.ready)
        assertEquals(0, lost + repeated)
        assertTrue(line.spoken.isNotEmpty() && latency != null && latency in 0..1200)
    }

    private fun both(offset: Int, reply: Boolean = false, second: Boolean = false) {
        for (route in listOf(Route.SERVER, Route.DEVICE)) measure(route, Timeline(offset, reply, second))
    }

    @Test fun tap() = bothTap()
    private fun bothTap() {
        for (route in Route.entries) measure(route, Timeline(-1, false, false))
    }
    @Test fun loading() = both(-800)
    @Test fun ready() = both(0)
    @Test fun ready100() = both(100)
    @Test fun ready300() = both(300)
    @Test fun ready500() = both(500)
    @Test fun nextTurn() = both(950, second = true)
    @Test fun reply400() = both(400, reply = true)
    @Test fun reply800() = both(800, reply = true)
}
