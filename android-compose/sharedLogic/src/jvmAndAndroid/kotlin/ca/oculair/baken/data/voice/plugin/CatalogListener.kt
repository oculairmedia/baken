package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.audio.AudioFrameSource
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.local.LocalRecognizerSession
import ca.oculair.baken.data.voice.local.LocalSpeechAvailability
import ca.oculair.baken.data.voice.local.PreparedRecognizer
import ca.oculair.baken.data.voice.local.LanguageSupport
import ca.oculair.baken.data.voice.session.turnPolicy
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

import kotlinx.coroutines.CancellationException

internal fun selectedListener(
    platform: LocalSpeechRecognizer,
    setup: VoiceSetupStore,
    build: () -> LocalSpeechRecognizer,
) = if (setup.listeningEngineId == null) platform else build()

internal class ModelPool(val files: SpeechFiles) {
    var users = 0
        private set
    private var removing = false

    @Synchronized fun reserve() { check(!removing); users++ }
    @Synchronized fun drop() { users-- }
    suspend fun remove(engine: SpeechManifest) {
        synchronized(this) {
            check(!removing && users == 0)
            removing = true
        }
        try { files.remove(engine) } finally { synchronized(this) { removing = false } }
    }
}

internal class CatalogListener(
    override val original: LocalSpeechRecognizer,
    private val setup: VoiceSetupStore,
    private val registry: SpeechRegistry,
    private val pool: ModelPool,
    private val library: (SpeechManifest) -> NativeBatchPort,
) : PreparedRecognizer, LanguageSupport, LocalSpeechRecognizer by original {
    private val engine = registry.engines.first { it.id == setup.listeningEngineId }
    private var closed = false
    private lateinit var source: AudioFrameSource
    private var decoder: NativeBatchDecoder? = null
    override var fellBack = false
    override val echoCancelled get() = this::source.isInitialized && source.echoCancelled && !fellBack
    override fun attach(source: AudioFrameSource) { this.source = source }
    override fun supports(language: String?) = engine.speaks(language)
    override fun availability(language: String?) =
        if (supports(language)) LocalSpeechAvailability.ON_DEVICE else LocalSpeechAvailability.UNAVAILABLE

    override suspend fun start(loaded: (Long) -> Unit) = decoder != null || acquire(loaded) != null

    override suspend fun prepare(
        request: LocalRecognitionRequest,
        output: () -> Boolean,
        loaded: (Long) -> Unit,
    ): LocalRecognizerSession {
        if (fellBack) return original.open(request)
        val running = decoder ?: acquire(loaded)
        if (running == null) {
            fellBack = true
            return original.open(request)
        }
        val frames = { source.frames().map { Frame(it.samples, output()) } }
        val policy = setup.setup.value.tuning.turnPolicy(source.echoCancelled)
        val borrowed = object : BatchDecoder by running {
            override val liveWords = setup.setup.value.tuning.livePartials ?: true
            override fun close() = Unit
        }
        return PluginRecognizer(engine, frames, policy, echoCancelled = source.echoCancelled, batch = { borrowed }) {
            _, _ -> error("Batch decoder required")
        }.open(request)
    }

    private suspend fun acquire(loaded: (Long) -> Unit): NativeBatchDecoder? {
        pool.files.restore(registry.engines)
        return registry.resolve<NativeBatchDecoder?>(Role.LISTENING, { null }) { selected ->
            check(selected == engine)
            pool.reserve()
            var acquired = false
            try {
                val ready = preload(selected, loaded)
                synchronized(this) {
                    if (closed) {
                        ready.close()
                        throw CancellationException("Listener released")
                    }
                    decoder = ready
                    acquired = true
                }
                ready
            } finally {
                if (!acquired) pool.drop()
            }
        }
    }

    @Synchronized override fun release() {
        closed = true
        decoder?.close() ?: return
        decoder = null
        pool.drop()
    }

    private suspend fun preload(engine: SpeechManifest, loaded: (Long) -> Unit): NativeBatchDecoder {
        val mark = TimeSource.Monotonic.markNow()
        val port = try {
            withContext(Dispatchers.IO) { library(engine) }
        } catch (missing: LinkageError) {
            throw IllegalStateException(missing)
        }
        val running = NativeBatchDecoder(pool.files.directory(engine), port)
        var success = false
        try {
            running.preload()
            loaded(mark.elapsedNow().inWholeMilliseconds)
            success = true
            return running
        } finally {
            if (!success) running.close()
        }
    }
}
