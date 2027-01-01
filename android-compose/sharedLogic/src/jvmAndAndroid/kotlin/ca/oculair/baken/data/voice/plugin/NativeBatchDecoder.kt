package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.VoiceText
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/** All batch engines share worker lifetime, cancellation, wiping and release. */
internal interface NativeBatchPort {
    fun open(directory: File): Long
    fun decode(handle: Long, samples: ShortArray): String?
    fun release(handle: Long)
}

internal interface MiskalPort : NativeBatchPort {
    override fun open(directory: File): Long {
        val weights = directory.resolve("miskal-en.fry")
        val vocab = directory.resolve("spm-en-1024-v1.model")
        check(weights.isFile && vocab.isFile)
        return load(weights.path, vocab.path)
    }
    fun load(weights: String, vocab: String): Long
}

internal object MiskalJni : MiskalPort {
    external override fun load(weights: String, vocab: String): Long
    external override fun decode(handle: Long, samples: ShortArray): String?
    external override fun release(handle: Long)
}

/** Only the worker touches the handle. Cancellation detaches the waiter, never frees a busy handle. */
internal class NativeBatchDecoder(private val directory: File, private val port: NativeBatchPort) : BatchDecoder {
    private val worker = Executors.newSingleThreadExecutor()
    private val pending = mutableSetOf<CompletableDeferred<VoiceText?>>()
    private var handle = 0L

    @Synchronized
    override fun submit(samples: ShortArray): Deferred<VoiceText?> {
        val result = CompletableDeferred<VoiceText?>()
        if (worker.isShutdown) {
            samples.fill(0)
            result.cancel()
            return result
        }
        pending.add(result)
        worker.execute {
            try {
                if (result.isActive) result.complete(transcribe(samples))
            } catch (expectedFailure: Exception) {
                result.completeExceptionally(expectedFailure)
            } catch (failure: LinkageError) {
                result.completeExceptionally(IllegalStateException(failure))
            } finally {
                samples.fill(0)
                synchronized(this) { pending.remove(result) }
            }
        }
        return result
    }

    suspend fun preload() {
        val ready = CompletableDeferred<Unit>()
        worker.execute {
            try {
                load()
                ready.complete(Unit)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                ready.cancel(cancel)
                throw cancel
            } catch (expectedFailure: Exception) {
                ready.completeExceptionally(expectedFailure)
            } catch (failure: LinkageError) {
                ready.completeExceptionally(IllegalStateException(failure))
            }
        }
        ready.await()
    }

    private fun load() {
        if (handle == 0L) {
            handle = port.open(directory)
            check(handle != 0L)
        }
    }

    private fun transcribe(samples: ShortArray): VoiceText? {
        load()
        return checkNotNull(port.decode(handle, samples)).takeUnless { it.isBlank() }?.let(::VoiceText)
    }

    @Synchronized
    override fun close() {
        if (worker.isShutdown) return
        pending.toList().forEach { it.cancel() }
        worker.execute { if (handle != 0L) port.release(handle) }
        worker.shutdown()
    }
}
