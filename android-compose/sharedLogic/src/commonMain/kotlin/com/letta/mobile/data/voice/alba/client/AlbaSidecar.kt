package com.letta.mobile.data.voice.alba.client

import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.AlbaJobId
import com.letta.mobile.data.voice.alba.wire.AutoEndReport
import com.letta.mobile.data.voice.alba.wire.JobResponse
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.LeaseOp
import com.letta.mobile.data.voice.alba.wire.LeaseResponse
import com.letta.mobile.data.voice.alba.wire.LiveTurnResponse
import com.letta.mobile.data.voice.alba.wire.PartialResponse
import com.letta.mobile.data.voice.alba.wire.TriageResponse
import com.letta.mobile.data.voice.alba.wire.TriageRid
import com.letta.mobile.data.voice.audio.PcmChunk
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration

/** Why a sidecar request failed. Fixed codes: nothing here carries a URL, a body or the user's words. */
enum class AlbaFailure {
    /** The sidecar could not be reached (connection refused, DNS, reset). */
    UNREACHABLE,

    /** The request took longer than its budget. */
    TIMED_OUT,

    /** HTTP 409: the lease is not held by this device and epoch. Never retried. */
    LEASE_LOST,

    /** HTTP 404: the job is unknown to the server. */
    NOT_FOUND,

    /** HTTP 400: the server refused the request. */
    REJECTED,

    /** HTTP 5xx: the sidecar or one of its upstreams failed. */
    SERVER_ERROR,

    /** The answer was not the expected shape. */
    BAD_RESPONSE,
}

/** A sidecar request failed with [failure] after any retries. The message names the code only. */
class AlbaException(
    /** What failed. */
    val failure: AlbaFailure,
    /** The HTTP status, or 0 when the failure was not an HTTP answer. */
    val status: Int = 0,
) : Exception("Alba sidecar request failed: $failure")

/** A lease answer with its HTTP status: a stale renew is a 409 whose body is still the lease state. */
data class LeaseReply(
    /** The HTTP status (200, or 409 for a stale renew). */
    val status: Int,
    /** The body. */
    val body: LeaseResponse,
)

/** The first thing a speech stream reports, before any audio. */
data class AlbaSpeechStart(
    /** The `X-Text-Chars` header: how long the text is, for estimating the clip. */
    val textChars: Int?,
    /** Whether the line came from the server's cache as one whole file. */
    val cached: Boolean,
)

/** One part of a speech stream. */
sealed interface AlbaSpeechPart {
    /** The stream was accepted; audio follows. */
    data class Started(
        /** What the headers said. */
        val start: AlbaSpeechStart,
    ) : AlbaSpeechPart

    /** The next run of decoded 24 kHz mono audio. */
    data class Audio(
        /** The samples. */
        val chunk: PcmChunk,
    ) : AlbaSpeechPart
}

/**
 * The sidecar's HTTP surface as the Alba features use it. Every call throws [AlbaException] on
 * failure; cancelling a call (or a speech flow) closes the connection, which is also how a job is
 * cancelled on the server.
 */
interface AlbaSidecar {
    /** `POST /hf/lease`. A stale renew returns a 409 [LeaseReply] instead of throwing. */
    suspend fun lease(op: LeaseOp, device: AlbaDeviceId, epoch: LeaseEpoch?): LeaseReply

    /** `POST /hf/partial`: the next piece of 24 kHz mono int16 capture audio. */
    suspend fun partial(
        rid: TriageRid,
        device: AlbaDeviceId,
        epoch: LeaseEpoch,
        pcm: ByteArray,
        pause: Boolean,
    ): PartialResponse

    /**
     * `POST /hf/triage` with [wav] (24 kHz mono 16-bit) and, for a follow-up, the previous exchange.
     * Retried with the same [rid] on a transport failure or a 502 (rule R21). A 502 that survives
     * the retries is returned as a response whose route is `error`.
     */
    suspend fun triage(
        rid: TriageRid,
        device: AlbaDeviceId,
        epoch: LeaseEpoch?,
        wav: ByteArray,
        context: String?,
        takeover: Boolean,
    ): TriageResponse

    /** `GET /hf/job/<id>?wait=`: one long-poll. A 404 returns a response with status `unknown`. Retried (R22). */
    suspend fun job(job: AlbaJobId, wait: Duration): JobResponse

    /** `GET /hf/job/<id>/speech`: the answer as streamed speech. Cancelling the collection cancels the job. */
    fun jobSpeech(job: AlbaJobId, device: AlbaDeviceId, epoch: LeaseEpoch): Flow<AlbaSpeechPart>

    /** `POST /hf/tts`: speaks [text]. Inside a turn pass [device] and [epoch]; without them the line is not lease-guarded. */
    fun tts(text: String, device: AlbaDeviceId?, epoch: LeaseEpoch?): Flow<AlbaSpeechPart>

    /** `POST /hf/live_turn`: whether one in-call utterance ends the conversation. */
    suspend fun liveTurn(device: AlbaDeviceId, epoch: LeaseEpoch, wav: ByteArray, assistantLast: String): LiveTurnResponse

    /** `POST /hf/auto_end`: counters only; failures are ignored by callers. */
    suspend fun autoEnd(report: AutoEndReport)
}
