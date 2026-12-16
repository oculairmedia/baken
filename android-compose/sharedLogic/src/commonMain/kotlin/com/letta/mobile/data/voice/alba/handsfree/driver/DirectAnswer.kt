package com.letta.mobile.data.voice.alba.handsfree.driver

import com.letta.mobile.data.voice.AudioLevel
import com.letta.mobile.data.voice.alba.client.AlbaException
import com.letta.mobile.data.voice.alba.client.AlbaFailure
import com.letta.mobile.data.voice.alba.client.AlbaSidecar
import com.letta.mobile.data.voice.alba.client.AlbaSpeechPart
import com.letta.mobile.data.voice.alba.handsfree.AlbaQuickActions
import com.letta.mobile.data.voice.alba.handsfree.input.DirectOutcome
import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.AlbaJobId
import com.letta.mobile.data.voice.alba.wire.JobStatus
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.TriageResponse
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.audio.PcmChunk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.time.Duration.Companion.seconds

/**
 * One direct answer, as `runDirect` does in the prototype: the quick action's sentence or, for a
 * lookup, the ack and then the job's streamed speech. The speech request is opened at once, before
 * the answer exists (R16), so synthesis starts server-side the moment the first sentence passes; the
 * ack is skipped when the answer's audio is already arriving. Cancelling the call closes the speech
 * stream, which is what cancels the job on the server (R17). A 409 anywhere ends it as
 * [DirectOutcome.LEASE_LOST]; any other failure falls back to speaking the job's text once.
 */
internal class DirectAnswer(
    private val sidecar: AlbaSidecar,
    private val player: AudioPlayer,
    private val quickActions: AlbaQuickActions,
    private val device: AlbaDeviceId,
    private val onLevel: (AudioLevel) -> Unit,
    private val onPlaying: (Boolean) -> Unit,
) {
    /** The text of what was spoken as the answer; set by [run], for the next follow-up's context. */
    var spoken: String? = null
        private set

    /** Runs [response] under [epoch] and says how it ended. */
    suspend fun run(response: TriageResponse, epoch: LeaseEpoch?): DirectOutcome = try {
        val action = response.action
        val job = response.job
        when {
            action != null -> {
                val line = quickActions.apply(action) ?: response.ack.orEmpty()
                spoken = line
                speakLine(line, epoch)
                DirectOutcome.COMPLETED
            }
            job != null -> lookup(job, response.ack.orEmpty(), epoch).also { spoken = answerOf(job) }
            else -> DirectOutcome.FAILED
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: AlbaException) {
        if (error.failure == AlbaFailure.LEASE_LOST) DirectOutcome.LEASE_LOST else DirectOutcome.FAILED
    } catch (error: Exception) {
        DirectOutcome.FAILED
    }

    private suspend fun lookup(job: AlbaJobId, ack: String, epoch: LeaseEpoch?): DirectOutcome = coroutineScope {
        val held = epoch ?: return@coroutineScope DirectOutcome.LEASE_LOST
        val speech = OpenSpeech(this, sidecar, job, device, held)
        yield()
        if (!speech.audioStarted() && ack.isNotBlank()) speakLine(ack, epoch)
        when (val ended = speech.play(player, onLevel, onPlaying)) {
            SpeechEnd.Completed -> DirectOutcome.COMPLETED
            SpeechEnd.LeaseLost -> DirectOutcome.LEASE_LOST
            is SpeechEnd.Broken -> fallbackToText(job, epoch, ended)
        }
    }

    private suspend fun answerOf(job: AlbaJobId): String? = try {
        sidecar.job(job, kotlin.time.Duration.ZERO).answer
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        null
    }

    private suspend fun fallbackToText(job: AlbaJobId, epoch: LeaseEpoch?, broken: SpeechEnd.Broken): DirectOutcome {
        if (broken.played) return DirectOutcome.FAILED
        var status = sidecar.job(job, POLL_WAIT)
        while (status.jobStatus != JobStatus.DONE && status.jobStatus != JobStatus.UNKNOWN) status = sidecar.job(job, POLL_WAIT)
        val text = status.answer.orEmpty()
        if (status.jobStatus != JobStatus.DONE || text.isBlank()) return DirectOutcome.FAILED
        speakLine(text, epoch)
        return DirectOutcome.COMPLETED
    }

    private suspend fun speakLine(text: String, epoch: LeaseEpoch?) {
        if (text.isBlank()) return
        playParts(sidecar.tts(text, device, epoch), player, onLevel, onPlaying)
    }

    private companion object {
        val POLL_WAIT = 25.seconds
    }
}

/** How a speech stream ended. */
internal sealed interface SpeechEnd {
    /** Played to its end. */
    data object Completed : SpeechEnd

    /** The sidecar refused the stream or cut it for a lost lease. */
    data object LeaseLost : SpeechEnd

    /** Failed for another reason; [played] says whether any audio had already been heard. */
    data class Broken(val played: Boolean) : SpeechEnd
}

/** The job's speech stream, opened ahead of use and buffered so playback can start when the ack is done. */
private class OpenSpeech(
    scope: CoroutineScope,
    sidecar: AlbaSidecar,
    job: AlbaJobId,
    device: AlbaDeviceId,
    epoch: LeaseEpoch,
) {
    private val chunks = Channel<PcmChunk>(BUFFER)
    private val started = CompletableDeferred<Boolean>()
    private var failure: Throwable? = null
    private var delivered = false
    private val reader: Job = scope.launch {
        try {
            sidecar.jobSpeech(job, device, epoch).collect { part ->
                if (part is AlbaSpeechPart.Audio) {
                    started.complete(true)
                    chunks.send(part.chunk)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failure = error
        } finally {
            started.complete(false)
            chunks.close()
        }
    }

    /** Whether audio has begun to arrive; a hair of grace lets an already-streaming answer win over the ack. */
    suspend fun audioStarted(): Boolean = started.isCompleted && started.await()

    suspend fun play(player: AudioPlayer, onLevel: (AudioLevel) -> Unit, onPlaying: (Boolean) -> Unit): SpeechEnd {
        val source = flow { for (chunk in chunks) { delivered = true; emit(chunk) } }
        playChunks(source, player, onLevel, onPlaying)
        reader.join()
        return when (val error = failure) {
            null -> SpeechEnd.Completed
            is AlbaException -> if (error.failure == AlbaFailure.LEASE_LOST) SpeechEnd.LeaseLost else SpeechEnd.Broken(delivered)
            else -> SpeechEnd.Broken(delivered)
        }
    }

    private companion object {
        const val BUFFER = 64
    }
}

/** Plays the audio parts of [parts], marking [onPlaying] around it. */
internal suspend fun playParts(
    parts: Flow<AlbaSpeechPart>,
    player: AudioPlayer,
    onLevel: (AudioLevel) -> Unit,
    onPlaying: (Boolean) -> Unit,
) {
    val audio = flow { parts.collect { if (it is AlbaSpeechPart.Audio) emit(it.chunk) } }
    playChunks(audio, player, onLevel, onPlaying)
}

private suspend fun playChunks(chunks: Flow<PcmChunk>, player: AudioPlayer, onLevel: (AudioLevel) -> Unit, onPlaying: (Boolean) -> Unit) {
    onPlaying(true)
    try {
        player.play(chunks, onLevel)
    } finally {
        onPlaying(false)
    }
}
