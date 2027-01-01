package ca.oculair.baken.data.voice.vad.ear

import ca.oculair.baken.data.voice.vad.EndOfTurnPolicy
import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.vad.CaptureRecorder
import ca.oculair.baken.data.voice.vad.Hop
import ca.oculair.baken.data.voice.vad.HopObservation
import ca.oculair.baken.data.voice.vad.HopSplitter
import ca.oculair.baken.data.voice.vad.SpeechDetector
import ca.oculair.baken.data.voice.vad.TurnSignal
import ca.oculair.baken.data.voice.vad.TurnTracker
import kotlin.time.Duration

/** One microphone timeline. Consumers decide how to deliver each detected turn. */
internal class ListeningCore(
    format: AudioFrameFormat,
    policy: EndOfTurnPolicy,
    private val detector: SpeechDetector,
    tail: Duration,
    private val halfDuplex: Boolean,
) {
    private val limit = samplesOf(policy.maxTurn, format) + samplesOf(policy.preRoll, format) + detector.hop.samples
    val output = OutputGate(samplesOf(tail, format), limit)
    val tracker = TurnTracker(policy, format, detector.hop)
    val splitter = HopSplitter(detector.hop)
    val guardedHistory = samplesOf(CaptureRecorder.GUARDED_HISTORY, format)
    val recorder = CaptureRecorder(samplesOf(policy.preRoll, format), limit)

    /** Deliver each hop before its audio becomes eligible for the next onset. */
    inline fun accept(
        frame: AudioFrame,
        playing: () -> Boolean,
        mute: () -> Unit,
        deliver: (TurnSignal, Hop, Boolean) -> Unit,
    ) {
        for (hop in splitter.split(frame)) {
            val verdict = output.judge(hop.end.value, hop.samples.size, playing())
            if (halfDuplex && verdict == GateVerdict.MUTE_STARTED) mute()
            if (halfDuplex && verdict != GateVerdict.OPEN) continue
            val guarded = verdict != GateVerdict.OPEN
            recorder.guard(guarded)
            detector.setOutputActive(guarded)
            val signal = tracker.onHop(HopObservation(detector.probability(hop.samples), hop.end, guarded))
            deliver(signal, hop, guarded)
            recorder.remember(signal, hop, guardedHistory)
        }
    }

    /** End this listen without retaining microphone data. */
    fun wipe() {
        recorder.wipe()
        splitter.wipe()
    }
}
