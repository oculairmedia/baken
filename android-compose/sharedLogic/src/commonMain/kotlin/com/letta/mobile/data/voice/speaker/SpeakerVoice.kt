package com.letta.mobile.data.voice.speaker

import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import okio.FileSystem
import okio.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/** What a platform gives speaker verification: where the model is cached and how it is run. */
class SpeakerModelEnvironment(
    /** The filesystem the model is stored on. */
    val fileSystem: FileSystem,
    /** This app's own directory for the speaker model (a disposable cache; it may be deleted wholesale). */
    val directory: Path,
    /** Runs the model on this platform. */
    val models: SpeakerModelFactory,
)

/** Where an opened [SpeakerVerifier] comes from. */
interface SpeakerVerifierSource {
    /** The verifier if it is already open; never downloads or blocks. */
    fun ready(): SpeakerVerifier?

    /** Provisions (downloads when missing) and opens the verifier; null when it cannot. */
    suspend fun open(): SpeakerVerifier?
}

/** Where the enrolled voice is kept (an encrypted store on the device). */
interface SpeakerTemplates {
    /** The enrolled voice, or null. */
    val template: StateFlow<SpeakerTemplate?>

    /** Keeps [template], replacing any earlier one. */
    fun save(template: SpeakerTemplate)

    /** Forgets the enrolled voice. */
    fun clear()
}

/**
 * Barge-in by the enrolled voice only. Off until the person enrolls: then [gate] is null and every
 * confirmed barge-in interrupts as before. Enrolled, [gate] admits only speech whose embedding reaches
 * the threshold's cosine similarity with the stored template; until the model is open (it is opened in
 * the background by [warm] when a session starts, never during a barge-in) the gate lets barge-ins through.
 */
class SpeakerVoice(
    private val store: SpeakerTemplates,
    private val source: SpeakerVerifierSource,
    private val onVerdict: (SpeakerVerdict) -> Unit = {},
) {
    /** The enrolled voice, if any. */
    val template: StateFlow<SpeakerTemplate?> get() = store.template

    /** The gate for proposed barge-ins at [threshold], or null when nobody is enrolled. */
    fun gate(threshold: Float): BargeInGate? {
        val enrolled = store.template.value ?: return null
        return SpeakerGate({ source.ready() }, enrolled, threshold, onVerdict)
    }

    /** Opens the model in [scope] when someone is enrolled, so the gate can judge from the first barge-in. */
    fun warm(scope: CoroutineScope) {
        if (store.template.value != null && source.ready() == null) scope.launch { source.open() }
    }

    /** A new enrollment, once the model is available; null when it cannot be had (no host, a failed download). */
    suspend fun enroll(): SpeakerEnrollment? = source.open()?.let(::SpeakerEnrollment)

    /** Keeps [template] as the enrolled voice. */
    fun save(template: SpeakerTemplate) = store.save(template)

    /** Forgets the enrolled voice; barge-in works as without enrollment. */
    fun forget() = store.clear()

    /** Defaults. */
    companion object {
        /** How long one enrollment utterance is recorded. */
        val UTTERANCE: Duration = 4.seconds

        /** The frames enrollment records: 16 kHz mono. */
        val FORMAT: AudioFrameFormat = AudioFrameFormat(sampleRateHz = SpeakerFeatures.SAMPLE_RATE_HZ)

        /**
         * Records [length] of [microphone] (which must produce [FORMAT]); the caller owns and wipes the
         * result. Stops early, returning what it has, when the microphone ends.
         */
        suspend fun record(microphone: AudioFrameSource, length: Duration = UTTERANCE): ShortArray {
            require(microphone.format.sampleRateHz == FORMAT.sampleRateHz && microphone.format.channels == 1) {
                "Enrollment records 16 kHz mono"
            }
            val wanted = (length.toDouble(DurationUnit.SECONDS) * FORMAT.sampleRateHz).toInt()
            val out = ShortArray(wanted)
            var filled = 0
            microphone.frames().takeWhile { filled < wanted }.collect { frame ->
                val take = minOf(frame.samples.size, wanted - filled)
                frame.samples.copyInto(out, filled, 0, take)
                filled += take
            }
            if (filled == wanted) return out
            return out.copyOf(filled).also { out.fill(0) }
        }
    }
}
