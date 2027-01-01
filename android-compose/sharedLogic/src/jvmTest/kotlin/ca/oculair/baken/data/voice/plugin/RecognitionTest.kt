package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Claims

import ca.oculair.baken.data.voice.plugin.runtime.Frame

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.local.LocalEarConfig
import ca.oculair.baken.data.voice.local.LocalEarObserver
import ca.oculair.baken.data.voice.local.LocalHandoverReason
import ca.oculair.baken.data.voice.local.LocalRecognitionEvent as Event
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.local.LocalSpeechAvailability
import ca.oculair.baken.data.voice.local.LocalVoiceEar
import ca.oculair.baken.data.voice.vad.DetectorHop
import ca.oculair.baken.data.voice.vad.SpeechDetector
import ca.oculair.baken.data.voice.vad.SpeechProbability
import ca.oculair.baken.data.voice.session.telemetry.TurnTimings
import ca.oculair.baken.data.voice.session.telemetry.VoiceTelemetryValue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class RecognitionTest {
    private val engine = SpeechPluginTest().fixture("ear")
    private val request = LocalRecognitionRequest()
    private fun hops(count: Int, value: Int) = List(count) { Frame(ShortArray(256) { value.toShort() }) }

    private fun recognizer(turn: Probe, input: List<Frame>, claims: Claims = engine.capabilities) =
        PluginRecognizer(engine.copy(capabilities = claims), { input.asFlow() },
            context = { listOf("Baken") }, detector = { Detector() }) { _, words ->
            turn.words = words
            turn.checkStage("create")
            turn
        }

    @Test
    fun readyRequiresMicrophoneAudio() = runTest {
        var delivered = false
        val plugin = PluginRecognizer(engine, {
            flow {
                kotlinx.coroutines.delay(250)
                delivered = true
                emit(hops(1, 2).single())
            }
        }) { _, _ -> Probe() }
        val event = plugin.open(request).recognize().events.first()
        assertEquals(Event.Ready, event)
        assertTrue(delivered)
    }

    @Test
    fun noReadAheadPastTheEndingHop() = runTest {
        var reads = 0
        val input = hops(25, 2) + hops(57, 0) + hops(1, 3)
        val plugin = PluginRecognizer(engine.copy(capabilities = Claims(externalVad = true)), {
            input.asFlow().onEach { reads++ }
        }, detector = { Detector() }) { _, _ -> Probe() }
        plugin.open(request).recognize().events.toList()
        assertEquals(82, reads)
    }

    @Test
    fun sentence() = runTest {
        val probe = Probe()
        val input = hops(5, 1) + hops(25, 2) + hops(44, 0) + hops(25, 3) + hops(60, 0)
        val plugin = recognizer(probe, input, Claims(externalVad = true))
        val events = plugin.open(request).recognize().events.toList()
        assertEquals(1, events.filterIsInstance<Event.Final>().size)
        assertEquals(1.toShort(), probe.heard.first())
        assertTrue(3.toShort() in probe.heard)
    }

    @Test
    fun click() = runTest {
        val probe = Probe()
        val plugin = recognizer(probe, hops(1, 2) + hops(70, 0), Claims(externalVad = true))
        assertTrue(plugin.open(request).recognize().events.toList().none { it is Event.Final })
        assertTrue(probe.heard.isEmpty())
    }

    @Test
    fun outputTail() = runTest {
        val probe = Probe()
        val input = listOf(Frame(ShortArray(256), true)) + hops(24, 2) + hops(1, 3)
        recognizer(probe, input).open(request).recognize().events.toList()
        assertEquals(listOf<Short>(3), probe.heard)
    }

    @Test
    fun nativeErrors() = runTest {
        for (stage in listOf("create", "push", "partial", "final", "finish")) {
            val probe = Probe(stage)
            val plugin = recognizer(probe, hops(1, 2))
            assertTrue(plugin.open(request).recognize().events.toList().last() is Event.Failed, stage)
            assertEquals(stage != "create", probe.closed)
        }
    }

    @Test
    fun contextAndCancel() = runTest {
        for (supported in listOf(true, false)) {
            val probe = Probe()
            val plugin = recognizer(probe, hops(2, 2), Claims(endOfTurn = true, partials = true, contextWords = supported))
            val events = plugin.open(request).recognize().events.take(2).toList()
            assertTrue(events.last() is Event.Partial)
            assertEquals(if (supported) listOf("Baken") else emptyList(), probe.words)
            assertTrue(probe.closed && !probe.finished)
        }
    }

    @Test
    fun language() = runTest {
        val plugin = recognizer(Probe(), emptyList())
        assertEquals(LocalSpeechAvailability.ON_DEVICE, plugin.availability("en-CA"))
        assertEquals(LocalSpeechAvailability.UNAVAILABLE, plugin.availability("fr"))
        var reason: LocalHandoverReason? = null
        val observer = object : LocalEarObserver {
            override fun handedOver(reasonValue: LocalHandoverReason, toServer: Boolean) { reason = reasonValue }
        }
        LocalVoiceEar(plugin, config = LocalEarConfig(language = "fr", observer = observer)).listen().first()
        assertEquals(LocalHandoverReason.LANGUAGE, reason)
    }

    @Test
    fun implicitVad() = runTest {
        val probe = Probe()
        val plugin = PluginRecognizer(engine.copy(capabilities = Claims()), {
            flow {
                (hops(25, 2) + hops(60, 0)).forEach { emit(it) }
                awaitCancellation()
            }
        }, detector = { Detector() }) { _, _ -> probe }
        val events = withTimeout(1000) { plugin.open(request).recognize().events.toList() }
        assertTrue(events.last() is Event.Final)
    }

    @Test
    fun closingOneSessionLeavesAnotherSessionOnTheSameEngineActive() = runTest {
        val plugin = recognizer(Probe(), hops(2, 2), Claims(endOfTurn = true))
        val first = plugin.open(request)
        val second = plugin.open(request)
        val pending = first.recognize()
        first.close()
        assertTrue(pending.events.toList().isEmpty())
        assertTrue(second.recognize().events.toList().last() is Event.Final)
        second.close()
    }

    @Test
    fun closeAtEndOfSpeechReleasesTheDecoderWithoutFlushingOrPublishingAResult() = runTest {
        val probe = Probe()
        val session = recognizer(probe, hops(2, 2), Claims(endOfTurn = true)).open(request)
        val events = session.recognize().events.onEach {
            if (it == Event.EndOfSpeech) session.close()
        }.toList()
        assertEquals(Event.EndOfSpeech, events.last())
        assertTrue(probe.closed && !probe.finished)
    }

    @Test
    fun suspendedInput() = runTest {
        for (finish in listOf(true, false)) {
            val probe = Probe()
            var released = false
            val plugin = PluginRecognizer(engine, {
                flow {
                    try {
                        emit(hops(1, 2).single())
                        awaitCancellation()
                    } finally {
                        released = true
                    }
                }
            }) { _, _ -> probe }
            val session = plugin.open(request)
            val turn = session.recognize()
            val events = withTimeout(1000) {
                turn.events.onEach {
                    if (it is Event.Partial) {
                        if (finish) turn.finish() else session.close()
                    }
                }.toList()
            }
            assertTrue(released && probe.closed)
            assertEquals(finish, probe.finished)
            assertEquals(finish, events.last() is Event.Final)
            if (!finish) assertTrue(events.last() is Event.Partial)
        }
    }

    @Test
    fun duplexPlayback() = runTest {
        val probe = Probe()
        val plugin = PluginRecognizer(engine, {
            listOf(Frame(shortArrayOf(2), true), Frame(shortArrayOf(3))).asFlow()
        }, echoCancelled = true) { _, _ -> probe }
        plugin.open(request).recognize().events.toList()
        assertEquals(listOf<Short>(2, 3), probe.heard)
    }

    @Test
    fun slowFinish() = runTest {
        val clock = TestTimeSource()
        val probe = Probe { clock += 521.milliseconds }
        val input = hops(25, 2) + hops(60, 0)
        val plugin = PluginRecognizer(engine.copy(capabilities = Claims(externalVad = true)),
            { input.asFlow() }, detector = { Detector() }, clock = clock) { _, _ -> probe }
        val events = plugin.open(request).recognize().events.onEach {
            if (it == Event.EndOfSpeech) assertTrue(!probe.finished)
        }.toList()
        assertEquals(Event.EndOfSpeech, events[1])
        val result = events.last() as Event.Final
        val timings = TurnTimings(clock) {
            assertEquals(VoiceTelemetryValue.Numeric(912L), it.toMap()["decisionMs"])
            assertEquals(VoiceTelemetryValue.Numeric(521L), it.toMap()["sttMs"])
        }
        timings.heardLocally(result.flush, result.decision)
        timings.audioStarted()
    }

    private class Detector : SpeechDetector {
        override val hop = DetectorHop(256)
        override fun reset() = Unit
        override fun probability(samples: ShortArray) = SpeechProbability(if (samples.first() > 1) 1f else 0f)
    }

    private class Probe(private val failure: String = "", val delayFlush: () -> Unit = {}) : NativeTurn {
        val heard = mutableListOf<Short>()
        var words = emptyList<String>()
        var closed = false
        var finished = false
        fun checkStage(stage: String) = check(stage != failure)
        override fun push(samples: ShortArray) { checkStage("push"); heard.add(samples.first()) }
        override fun partial() = VoiceText("part").also { checkStage("partial") }
        override fun finalText(): VoiceText? {
            checkStage("final")
            return if (finished) VoiceText("done") else null
        }
        override fun finish() { checkStage("finish"); finished = true; delayFlush() }
        override fun close() { closed = true }
    }
}
