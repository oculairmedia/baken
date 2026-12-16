package com.letta.mobile.data.voice.alba.client

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException

private const val HTTP_BAD_REQUEST = 400
private const val HTTP_CONFLICT = 409
private const val HTTP_NOT_FOUND = 404
private const val HTTP_SERVER_ERROR = 500

/** The failure for an unexpected HTTP [status]. */
internal fun failureFor(status: Int): AlbaFailure = when {
    status == HTTP_CONFLICT -> AlbaFailure.LEASE_LOST
    status == HTTP_NOT_FOUND -> AlbaFailure.NOT_FOUND
    status in HTTP_BAD_REQUEST until HTTP_SERVER_ERROR -> AlbaFailure.REJECTED
    status >= HTTP_SERVER_ERROR -> AlbaFailure.SERVER_ERROR
    else -> AlbaFailure.BAD_RESPONSE
}

/** The failure for a transport [error]: a timeout, or anything else as unreachable. */
internal fun classifyTransport(error: Throwable): AlbaFailure = when (error) {
    is HttpRequestTimeoutException, is ConnectTimeoutException, is SocketTimeoutException -> AlbaFailure.TIMED_OUT
    else -> AlbaFailure.UNREACHABLE
}

/** Whether a failed idempotent request may be tried again: transport trouble and 5xx, never a lease loss. */
internal fun retryable(error: AlbaException): Boolean = when (error.failure) {
    AlbaFailure.UNREACHABLE, AlbaFailure.TIMED_OUT, AlbaFailure.SERVER_ERROR -> true
    AlbaFailure.LEASE_LOST, AlbaFailure.NOT_FOUND, AlbaFailure.REJECTED, AlbaFailure.BAD_RESPONSE -> false
}
