package ca.oculair.baken.data.voice.plugin

import java.security.MessageDigest
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Single owner of a private directory. Run on an IO dispatcher. */
internal class SpeechFiles(
    private val root: File,
    private val hash: (File) -> String = { it.sha256() },
) : InstallationIndex {
    private val index = MutableStateFlow(emptySet<SpeechManifest>())
    override val published = index.asStateFlow()
    private val writes = Mutex()

    fun directory(engine: SpeechManifest) = root.resolve(engine.id).resolve(engine.version)

    suspend fun restore(catalog: List<SpeechManifest>) = withContext(Dispatchers.IO) {
        writes.withLock {
            index.value = catalog.filter { engine ->
                engine.files.all { directory(engine).resolve(it.name).length() == it.size }
            }.toSet()
        }
    }

    override suspend fun verify(engine: SpeechManifest) = withContext(Dispatchers.IO) {
        writes.withLock {
            val valid = engine.files.all {
                val file = directory(engine).resolve(it.name)
                file.isFile && file.length() == it.size && hash(file) == it.sha256
            }
            if (!valid) index.value -= engine
            valid
        }
    }

    suspend fun remove(engine: SpeechManifest) = writes.withLock {
        index.value -= engine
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
                source(weight).use { input ->
                    input.interruptibleCopy { copyWeight(input, file, weight.size) { progress(total + it) } }
                }
                check(file.length() == weight.size)
                check(file.sha256() == weight.sha256)
                total += weight.size
            }
            currentCoroutineContext().ensureActive()
            publish(engine, stage)
        } finally {
            stage.deleteRecursively()
        }
    }

    private fun publish(engine: SpeechManifest, stage: File) {
        val target = directory(engine)
        val versions = target.parentFile!!
        versions.mkdirs()
        val backup = root.resolve(".previous")
        check(backup.deleteRecursively())
        if (target.exists()) check(target.renameTo(backup))
        if (!stage.renameTo(target)) {
            if (backup.exists()) check(backup.renameTo(target))
            error("Could not publish speech weights")
        }
        backup.deleteRecursively()
        index.value = index.value.filterNot { it.id == engine.id }.toSet() + engine
        versions.listFiles()?.filter { it != target }?.forEach { it.deleteRecursively() }
    }
}

private fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { stream ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private suspend fun copyWeight(input: InputStream, file: File, limit: Long, progress: (Long) -> Unit) {
    file.outputStream().use { output ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            check(total <= limit)
            output.write(buffer, 0, count)
            progress(total)
        }
    }
}

/** A blocking read cannot check its Job. A sibling closes the stream when that Job is cancelled. */
internal suspend fun InputStream.interruptibleCopy(copy: suspend () -> Unit) = coroutineScope {
    val closer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            close()
        }
    }
    try {
        copy()
    } finally {
        closer.cancel()
    }
}
