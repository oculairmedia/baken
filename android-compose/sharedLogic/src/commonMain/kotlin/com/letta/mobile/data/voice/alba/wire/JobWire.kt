package com.letta.mobile.data.voice.alba.wire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Where a direct job is. */
enum class JobStatus {
    /** Accepted, not started. */
    QUEUED,

    /** The worker is running. */
    WORKING,

    /** Finished; [JobResponse.answer] is final. */
    DONE,

    /** The server no longer knows the job (HTTP 404). */
    UNKNOWN,
}

/** The answer of `GET /hf/job/<id>`; diagnostic fields the server adds are ignored. */
@Serializable
data class JobResponse(
    /** The job's id (absent on a 404). */
    val id: AlbaJobId? = null,
    /** The status' wire name; see [jobStatus]. */
    val status: String,
    /** The final answer; empty while working. */
    val answer: String? = null,
    /** The sentences released so far. */
    val parts: List<String>? = null,
    /** Why the answer was refused (no evidence), if it was. */
    val refused: String? = null,
    /** What failed, if the worker did. */
    val error: String? = null,
    /** `caller`, `toolfirst` or `normal`. */
    val mode: String? = null,
    /** Seconds the worker took. */
    @SerialName("worker_s") val workerSeconds: Double? = null,
    /** The job began from a speculative partial. */
    val speculative: Boolean? = null,
) {
    /** The status. */
    val jobStatus: JobStatus
        get() = when (status) {
            "queued" -> JobStatus.QUEUED
            "working" -> JobStatus.WORKING
            "done" -> JobStatus.DONE
            else -> JobStatus.UNKNOWN
        }
}
