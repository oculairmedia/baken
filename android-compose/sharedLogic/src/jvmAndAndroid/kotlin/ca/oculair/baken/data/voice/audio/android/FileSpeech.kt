package ca.oculair.baken.data.voice.audio.android

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.pcm.WavCodec
import ca.oculair.baken.data.voice.audio.pcm.WavParse
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.audio.port.SpeechFailure
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal data class SpeechVoice(val name: String, val locale: Locale, val network: Boolean)

internal interface SpeechEngine {
    fun language(locale: Locale): Boolean
    fun voices(): List<SpeechVoice>
    fun select(name: String)
    fun write(text: String, speed: Float, file: File, done: (String, Boolean) -> Unit): Boolean
    fun stop()
    fun shutdown()
}

internal class FileSpeech(
    owner: CoroutineScope,
    open: ((Boolean) -> Unit) -> SpeechEngine,
) : DeviceSpeech {
    private val lifetime = SupervisorJob()
    private val initialized = CompletableDeferred<Boolean>(lifetime)
    private val available = CompletableDeferred<SpeechEngine>(lifetime)
    private val gate = Mutex()

    init {
        owner.launch(Dispatchers.IO) {
            lifetime.ensureActive()
            runCatching { open { initialized.complete(it) } }
                .onSuccess { engine ->
                    lifetime.invokeOnCompletion { engine.release() }
                    available.complete(engine)
                }
                .onFailure { available.completeExceptionally(SpeechFailure.EngineMissing()) }
        }
    }

    override fun stream(text: VoiceText, speed: SpeechSpeed): Flow<PcmChunk> = flow {
        val chunk = gate.withLock {
            lifetime.ensureActive()
            val engine = withTimeoutOrNull(15.seconds) { available.await() } ?: throw SpeechFailure.TimedOut()
            if (!initialized.success(15.seconds)) throw SpeechFailure.EngineMissing()
            runCatching { engine.synthesize(text, speed) }.getOrElse { error ->
                if (error is CancellationException || error is SpeechFailure) throw error
                throw SpeechFailure.SynthesisFailed()
            }
        }
        lifetime.ensureActive()
        emit(chunk)
    }.flowOn(Dispatchers.IO)

    private suspend fun SpeechEngine.synthesize(text: VoiceText, speed: SpeechSpeed): PcmChunk {
        chooseVoice()
        val file = File.createTempFile("voice", ".wav")
        val result = CompletableDeferred<Boolean>(lifetime)
        try {
            lifetime.ensureActive()
            val accepted = write(text.value, speed.value, file) { id, ok ->
                if (id == file.name) result.complete(ok)
            }
            if (!accepted || !result.success(60.seconds)) throw SpeechFailure.SynthesisFailed()
            lifetime.ensureActive()
            val audio = (WavCodec.parse(file.readBytes()) as? WavParse.Decoded)?.audio
                ?: throw SpeechFailure.SynthesisFailed()
            return PcmChunk(audio.samples, audio.format)
        } finally {
            result.cancel()
            if (lifetime.isActive) runCatching { stop() }
            file.delete()
        }
    }

    private fun SpeechEngine.chooseVoice() {
        val locale = Locale.getDefault()
        if (!language(locale)) throw SpeechFailure.LanguageMissing()
        val offline = voices().filter { it.locale.language == locale.language && !it.network }
        val preferred = offline.firstOrNull { it.locale == locale } ?: offline.firstOrNull()
        if (preferred != null) select(preferred.name)
    }

    override fun close() {
        lifetime.cancel()
    }

    private fun SpeechEngine.release() {
        runCatching { stop() }
        runCatching { shutdown() }
    }
}

private suspend fun CompletableDeferred<Boolean>.success(timeout: Duration): Boolean =
    withTimeoutOrNull(timeout) { await() } ?: throw SpeechFailure.TimedOut()
