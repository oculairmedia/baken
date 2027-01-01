package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.pairing.journey.device.copyModelFile
import ca.oculair.baken.data.pairing.journey.device.sha256
import ca.oculair.baken.data.pairing.journey.device.verifyModel
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Single owner of a private directory. Run on an IO dispatcher. */
internal class SpeechFiles(private val root: File) {
    private val writes = Mutex()

    fun directory(engine: SpeechManifest) = root.resolve(engine.id).resolve(engine.version)

    fun installed(engine: SpeechManifest): Boolean = engine.files.all {
        val file = directory(engine).resolve(it.name)
        file.isFile && file.length() == it.size && file.sha256() == it.sha256
    }

    suspend fun remove(engine: SpeechManifest) = writes.withLock {
        check(directory(engine).deleteRecursively())
    }

    suspend fun install(
        engine: SpeechManifest,
        progress: (Long) -> Unit = {},
        source: suspend (Weight) -> InputStream,
    ) = writes.withLock {
        if (installed(engine)) return@withLock
        val stage = root.resolve(".incoming")
        check(stage.deleteRecursively() && stage.mkdirs())
        try {
            var total = 0L
            for (weight in engine.files) {
                val file = stage.resolve(weight.name)
                source(weight).use { input -> copyModelFile(input, file) { progress(total + it) } }
                check(file.length() == weight.size)
                file.verifyModel(weight.sha256)
                total += weight.size
            }
            currentCoroutineContext().ensureActive()
            val target = directory(engine)
            target.parentFile!!.mkdirs()
            check(target.deleteRecursively() && stage.renameTo(target))
        } finally {
            stage.deleteRecursively()
        }
    }
}
