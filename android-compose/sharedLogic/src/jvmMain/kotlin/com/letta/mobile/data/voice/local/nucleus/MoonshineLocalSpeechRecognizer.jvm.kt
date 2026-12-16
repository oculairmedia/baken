package com.letta.mobile.data.voice.local.nucleus

import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.audio.AudioCapture
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.desktop.DesktopAudio
import com.letta.mobile.data.voice.local.LocalRecognition
import com.letta.mobile.data.voice.local.LocalRecognitionError
import com.letta.mobile.data.voice.local.LocalRecognitionEvent
import com.letta.mobile.data.voice.local.LocalRecognitionRequest
import com.letta.mobile.data.voice.local.LocalRecognizerSession
import com.letta.mobile.data.voice.local.LocalSpeechAvailability
import com.letta.mobile.data.voice.local.LocalSpeechRecognizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/** The desktop launcher opts in only when the offline English model is installed. */
internal class MoonshineLocalSpeechRecognizer(
    private val directory: Path? = System.getProperty("baken.stt.moonshineDir")?.let { runCatching { Path.of(it) }.getOrNull() },
    private val capture: AudioCapture = DesktopAudio.capture(),
    private val start: (Path) -> Process = ::startMoonshine,
) : LocalSpeechRecognizer {
    override fun availability(language: String?): LocalSpeechAvailability {
        val locale = language?.let(Locale::forLanguageTag) ?: Locale.getDefault()
        return if (locale.language == "en" && directory != null && installed(directory)) {
            LocalSpeechAvailability.ON_DEVICE
        } else {
            LocalSpeechAvailability.UNAVAILABLE
        }
    }

    override fun open(request: LocalRecognitionRequest): LocalRecognizerSession {
        val path = requireNotNull(directory)
        return MoonshineSession(capture) { start(path) }
    }
}

private fun installed(path: Path): Boolean = path.isAbsolute && Files.isRegularFile(path.resolve(PYTHON)) &&
    Files.isRegularFile(path.resolve("recognize.py")) && modelFiles.all { Files.isRegularFile(path.resolve(MODEL).resolve(it)) }

private val modelFiles = listOf(
    "adapter.ort", "cross_kv.ort", "decoder_kv.ort", "encoder.ort", "frontend.model.ort", "frontend.weights.ort",
    "streaming_config.json", "tokenizer.bin",
)

private fun startMoonshine(path: Path): Process = ProcessBuilder(
    path.resolve(PYTHON).toString(), "-I", "-u", "recognize.py", MODEL,
).directory(path.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()

private const val PYTHON = "env/Scripts/python.exe"
private const val MODEL = "download.moonshine.ai/model/medium-streaming-en/quantized_26_11_02"
private const val START_TIMEOUT_MS = 15_000L
private const val FINISH_TIMEOUT_MS = 5_000L

private class MoonshineSession(private val capture: AudioCapture, private val start: () -> Process) : LocalRecognizerSession {
    private val active = AtomicReference<Job?>()
    @Volatile private var closed = false

    override fun recognize(): LocalRecognition = object : LocalRecognition {
        private val finish = CompletableDeferred<Unit>()

        override fun finish() { finish.complete(Unit) }

        override val events: Flow<LocalRecognitionEvent> = callbackFlow<LocalRecognitionEvent> {
            val job = checkNotNull(coroutineContext[Job])
            if (!active.compareAndSet(null, job)) {
                send(LocalRecognitionEvent.Failed(LocalRecognitionError.BUSY))
            } else {
                try {
                    if (!closed) listen(start(), capture, finish)
                } finally {
                    active.compareAndSet(job, null)
                }
            }
            close()
        }.flowOn(Dispatchers.IO).catch { failure ->
            if (failure !is IOException) throw failure
            emit(LocalRecognitionEvent.Failed(LocalRecognitionError.SERVICE))
        }
    }

    override fun close() {
        closed = true
        active.get()?.cancel()
    }
}

private suspend fun ProducerScope<LocalRecognitionEvent>.listen(
    process: Process,
    capture: AudioCapture,
    finish: CompletableDeferred<Unit>,
) {
    val startup = launch {
        delay(START_TIMEOUT_MS)
        process.destroyForcibly()
    }
    val reader = launch {
        val lines = process.inputStream.bufferedReader()
        val terminal = try {
            if (lines.readLine() == "READY") {
                startup.cancel()
                streamAudio(this, process, capture, finish)
                send(LocalRecognitionEvent.Ready)
                readResult(lines)
            } else {
                LocalRecognitionEvent.Failed(LocalRecognitionError.SERVICE)
            }
        } catch (_: IOException) {
            LocalRecognitionEvent.Failed(LocalRecognitionError.SERVICE)
        }
        if (terminal is LocalRecognitionEvent.Final) send(LocalRecognitionEvent.EndOfSpeech)
        send(terminal)
        close()
    }
    awaitClose {
        startup.cancel()
        reader.cancel()
        process.destroyForcibly()
    }
}

private fun ProducerScope<LocalRecognitionEvent>.streamAudio(
    scope: CoroutineScope,
    process: Process,
    capture: AudioCapture,
    finish: CompletableDeferred<Unit>,
) {
    val writer = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
        try {
            process.outputStream.use { output ->
                capture.capture(PcmFormat()).catch {
                    trySend(LocalRecognitionEvent.Failed(LocalRecognitionError.AUDIO))
                    close()
                }.collect { chunk ->
                    output.write(chunk.bytes)
                    output.flush()
                }
            }
        } catch (_: IOException) {
            // A final transcript can close the pipe while the microphone is still writing.
        }
    }
    scope.launch {
        finish.await()
        writer.cancel()
        delay(FINISH_TIMEOUT_MS)
        process.destroyForcibly()
    }
}

private suspend fun ProducerScope<LocalRecognitionEvent>.readResult(lines: java.io.BufferedReader): LocalRecognitionEvent {
    while (true) {
        val line = lines.readLine().orEmpty()
        val text = VoiceText(line.substringAfter('\t', ""))
        when (line.substringBefore('\t')) {
            "PARTIAL" -> send(LocalRecognitionEvent.Partial(text))
            "FINAL" -> return LocalRecognitionEvent.Final(text)
            "EMPTY" -> return LocalRecognitionEvent.Failed(LocalRecognitionError.NO_MATCH)
            else -> break
        }
    }
    return LocalRecognitionEvent.Failed(LocalRecognitionError.SERVICE)
}
