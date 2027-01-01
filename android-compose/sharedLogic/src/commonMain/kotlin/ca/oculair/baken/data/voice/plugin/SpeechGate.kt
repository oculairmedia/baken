package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.runtime.Frame

import ca.oculair.baken.data.voice.vad.ear.EarTurnReport
import ca.oculair.baken.data.voice.audio.pcm.PcmLevels
import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.audio.AudioFrameFormat
import ca.oculair.baken.data.voice.audio.SamplePosition
import ca.oculair.baken.data.voice.vad.ear.ListeningCore
import ca.oculair.baken.data.voice.vad.EndOfTurnPolicy
import ca.oculair.baken.data.voice.vad.Hop
import ca.oculair.baken.data.voice.vad.SpeechDetector
import ca.oculair.baken.data.voice.vad.TurnSignal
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
    private val external = detector?.let { NativeDelivery(policy, it, duplex) }
    private var position = 0L
    val report get() = external?.report
    val decision: Duration? get() = external?.decision
    var started = false
        private set

    fun accept(frame: Frame, turn: NativeTurn): Boolean {
        val audio = AudioFrame(frame.samples, SamplePosition(position))
        position += frame.samples.size
        if (external != null) {
            val keep = external.accept(audio, frame.outputActive) { push(turn, it) }
            if (turn is BatchTurn && started) turn.observe(external.voiceEnd, decision, keep)
            return keep
        }
        val muted = output.judge(position, frame.samples.size, frame.outputActive) != GateVerdict.OPEN
        if (!muted || duplex) push(turn, frame.samples)
        return true
    }

    private fun push(turn: NativeTurn, samples: ShortArray) {
        turn.push(samples)
        started = true
    }

    override fun close() { external?.reset() }
}

/** Streams confirmed PCM to a decoder; the shared core owns detection and history. */
private class NativeDelivery(policy: EndOfTurnPolicy, private val detector: SpeechDetector, duplex: Boolean) {
    private val core = ListeningCore(AudioFrameFormat(), policy, detector, VadEarConfig.DEFAULT_OUTPUT_TAIL, !duplex)
    var decision: Duration? = null
        private set
    private val tracker = core.tracker
    val voiceEnd get() = tracker.lastVoiceEnd
    private var peak = -120.0
    val report get() = EarTurnReport((tracker.voicedSamples / 16_000.0).seconds, peak, detector.noiseFloorDb)
    private val recorder = core.recorder

    fun accept(frame: AudioFrame, playing: Boolean, push: (ShortArray) -> Unit): Boolean {
        core.accept(frame, { playing }, { reset() }) { signal, hop, _ ->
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
    }

    fun reset() {
        tracker.drop()
        core.wipe()
        detector.reset()
    }
}
