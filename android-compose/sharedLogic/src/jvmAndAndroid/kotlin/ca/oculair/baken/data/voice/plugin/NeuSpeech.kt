package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.audio.port.DeviceSpeech
import ca.oculair.baken.data.voice.endpoint.SpeechSpeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun interface AudioSink : ca.oculair.baken.data.voice.plugin.runtime.SpeechCallback {
    fun accept(samples: ShortArray): Boolean
}

internal interface NeuPort {
    fun open(root: ByteArray, nora: Boolean): Long
    fun speak(handle: Long, text: ByteArray, sink: AudioSink): Boolean
    fun release(handle: Long)
}

internal object NeuNative : NeuPort {
    external override fun open(root: ByteArray, nora: Boolean): Long
    external override fun speak(handle: Long, text: ByteArray, sink: AudioSink): Boolean
    external override fun release(handle: Long)
}

/** Single session, single writer. Native callbacks stop on cancellation; release waits for JNI exit. */
internal class NeuSpeech(owner: CoroutineScope, private val port: NeuPort, open: suspend () -> Long) : DeviceSpeech {
    private val lifetime = SupervisorJob(owner.coroutineContext[Job])
    private val worker = owner + lifetime + Dispatchers.IO
    private val serial = Mutex()
    private var handle = 0L
    private val ready = worker.async {
        handle = open()
        check(handle != 0L)
    }

    init {
        lifetime.invokeOnCompletion { if (handle != 0L) port.release(handle) }
    }

    override fun stream(text: VoiceText, speed: SpeechSpeed) = channelFlow<PcmChunk> {
        val task = worker.async {
            ready.await()
            serial.withLock {
                check(port.speak(handle, text.value.encodeToByteArray()) { data ->
                    isActive && trySendBlocking(PcmChunk(data, PcmFormat(24_000))).isSuccess
                })
            }
        }
        try {
            task.await()
        } finally {
            task.cancel()
        }
    }.flowOn(Dispatchers.IO)

    override fun close() = lifetime.cancel()
}
