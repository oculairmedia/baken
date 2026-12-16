package com.letta.mobile.data.voice.alba.client

import com.letta.mobile.data.voice.audio.pcm.VoiceAudioException
import com.letta.mobile.data.voice.audio.pcm.WavStreamDecoder
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.time.Duration

/**
 * Streamed speech responses (chunked WAV with placeholder sizes) as flows of decoded PCM, using the
 * shared [WavStreamDecoder]. Retries (rule R22) happen only until the first audio part was
 * delivered: once audio has played, a cut stream ends the flow instead of repeating words.
 */
internal class SpeechStreams(
    private val retry: AlbaRetryPolicy,
    private val pause: suspend (Duration) -> Unit,
) {
    /** A flow over the response of [prepare], which is called once per attempt. */
    fun stream(prepare: suspend () -> HttpStatement): Flow<AlbaSpeechPart> = flow {
        var delivered = false
        var failure: AlbaException? = null
        for (attempt in 1..retry.fetchAttempts) {
            try {
                prepare().execute { response -> delivered = readStream(response) { emit(it) } || delivered }
                return@flow
            } catch (error: CancellationException) {
                throw error
            } catch (error: AlbaException) {
                if (delivered || !retryable(error)) throw error
                failure = error
            } catch (error: VoiceAudioException) {
                throw AlbaException(AlbaFailure.BAD_RESPONSE, 0).also { it.initCause(error) }
            } catch (error: Exception) {
                val wrapped = AlbaException(classifyTransport(error))
                if (delivered || !retryable(wrapped)) throw wrapped
                failure = wrapped
            }
            if (attempt < retry.fetchAttempts) pause(retry.fetchStep * attempt)
        }
        throw failure ?: AlbaException(AlbaFailure.UNREACHABLE)
    }

    /** Emits the response's parts; true when at least one audio part was emitted. */
    private suspend fun readStream(response: HttpResponse, emit: suspend (AlbaSpeechPart) -> Unit): Boolean {
        val status = response.status.value
        if (status != HTTP_OK) throw AlbaException(failureFor(status), status)
        emit(AlbaSpeechPart.Started(startOf(response)))
        val channel = response.bodyAsChannel()
        val decoder = WavStreamDecoder()
        val buffer = ByteArray(CHUNK_BYTES)
        var audio = false
        while (true) {
            val read = channel.readAvailable(buffer, 0, buffer.size)
            if (read < 0) break
            if (read == 0) continue
            decoder.push(buffer.copyOf(read))?.let {
                audio = true
                emit(AlbaSpeechPart.Audio(it))
            }
        }
        decoder.finish()
        return audio
    }

    private fun startOf(response: HttpResponse): AlbaSpeechStart = AlbaSpeechStart(
        textChars = response.headers[HEADER_TEXT_CHARS]?.toIntOrNull(),
        cached = response.headers[HEADER_CACHE] == CACHE_HIT,
    )

    private companion object {
        const val HTTP_OK = 200
        const val CHUNK_BYTES = 8 * 1024
        const val HEADER_TEXT_CHARS = "X-Text-Chars"
        const val HEADER_CACHE = "X-TTS-Cache"
        const val CACHE_HIT = "hit"
    }
}

/** Streams run as long as audio keeps arriving: no overall request timeout, only an idle one. */
internal fun HttpRequestBuilder.streamTimeouts(idle: Duration) {
    timeout {
        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        socketTimeoutMillis = idle.inWholeMilliseconds
    }
}
