package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.vad.ear.EarTurnReport
import ca.oculair.baken.data.voice.audio.pcm.PcmLevels
import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.SamplePosition
import ca.oculair.baken.data.voice.vad.CaptureRecorder
import ca.oculair.baken.data.voice.vad.EndOfTurnPolicy
import ca.oculair.baken.data.voice.vad.Hop
import ca.oculair.baken.data.voice.vad.HopObservation
import ca.oculair.baken.data.voice.vad.HopSplitter
import ca.oculair.baken.data.voice.vad.SpeechDetector
import ca.oculair.baken.data.voice.vad.TurnSignal
import ca.oculair.baken.data.voice.vad.TurnTracker
import ca.oculair.baken.data.voice.vad.ear.GateVerdict
import ca.oculair.baken.data.voice.vad.ear.OutputGate
import ca.oculair.baken.data.voice.vad.ear.VadEarConfig
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.Duration.Companion.seconds

private fun samples(duration: Duration) = (duration.toDouble(DurationUnit.SECONDS) * 16_000).toLong()

/** Half duplex by default; echo-cancelled sources may enable the ear's guarded barge-in. */
internal class SpeechGate(
    policy: EndOfTurnPolicy,
    detector: SpeechDetector?,
    private val duplex: Boolean,
) : AutoCloseable {
    private val output = OutputGate(samples(VadEarConfig.DEFAULT_OUTPUT_TAIL), samples(policy.maxTurn))
    private val external = detector?.let { ExternalGate(policy, it) }
    private var position = 0L
    val report get() = external?.report
    val decision: Duration? get() = external?.decision
    var started = false
        private set

    fun accept(frame: Frame, turn: NativeTurn): Boolean {
        val audio = AudioFrame(frame.samples, SamplePosition(position))
        position += frame.samples.size
        val muted = output.judge(position, frame.samples.size, frame.outputActive) != GateVerdict.OPEN
        if (muted && !duplex) {
            external?.reset()
            return true
        }
        if (external != null) {
            val keep = external.accept(audio, muted) { push(turn, it) }
            if (turn is BatchTurn && started) turn.observe(external.voiceEnd, decision, keep)
            return keep
        }
        push(turn, frame.samples)
        return true
    }

    private fun push(turn: NativeTurn, samples: ShortArray) {
        turn.push(samples)
        started = true
    }

    override fun close() { external?.reset() }
}

private class ExternalGate(policy: EndOfTurnPolicy, private val detector: SpeechDetector) {
    var decision: Duration? = null
        private set
    private val tracker = TurnTracker(policy, AudioFrameFormat(), detector.hop)
    val voiceEnd get() = tracker.lastVoiceEnd
    private var peak = -120.0
    val report get() = EarTurnReport((tracker.voicedSamples / 16_000.0).seconds, peak, detector.noiseFloorDb)
    private val split = HopSplitter(detector.hop)
    private val guardedHistory = samples(CaptureRecorder.GUARDED_HISTORY)
    private val recorder = CaptureRecorder(samples(policy.preRoll), samples(policy.maxTurn + policy.preRoll))

    fun accept(frame: AudioFrame, muted: Boolean, push: (ShortArray) -> Unit): Boolean {
        recorder.guard(muted)
        detector.setOutputActive(muted)
        for (hop in split.split(frame)) {
            val observed = HopObservation(detector.probability(hop.samples), hop.end, muted)
            val signal = tracker.onHop(observed)
            if (signal == TurnSignal.Candidate) peak = -120.0
            if (tracker.recording) peak = maxOf(peak, PcmLevels.dbfs(hop.samples))
            if (tracker.lastVoiceEnd > 0) decision = ((hop.end.value - tracker.lastVoiceEnd) / 16_000.0).seconds
            if (signal is TurnSignal.Ended) {
                recorder.wipe()
                return false
            }
            feed(signal, hop, push)
        }
        return true
    }

    private fun feed(signal: TurnSignal, hop: Hop, push: (ShortArray) -> Unit) {
        when (signal) {
            TurnSignal.Candidate -> recorder.begin()
            TurnSignal.Confirmed -> push(recorder.finish())
            is TurnSignal.Abandoned -> recorder.discard()
            else -> Unit
        }
        when {
            tracker.confirmed -> push(hop.samples)
            tracker.recording -> recorder.record(hop.samples)
        }
        recorder.remember(signal, hop, guardedHistory)
    }

    fun reset() {
        tracker.drop()
        split.wipe()
        recorder.wipe()
        detector.reset()
    }
}
