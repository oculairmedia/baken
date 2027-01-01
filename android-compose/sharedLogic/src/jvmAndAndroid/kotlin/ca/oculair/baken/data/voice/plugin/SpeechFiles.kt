package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest
import ca.oculair.baken.data.voice.plugin.manifest.Weight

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
    private val verified = mutableMapOf<File, Pair<Weight, Long>>()

    /** Under writes, reuse a digest only for unchanged, private, immutable weights. */
    private fun matches(file: File, weight: Weight): Boolean {
        if (!file.isFile || file.length() != weight.size) return false
        val stamp = weight to file.lastModified()
        if (verified[file] == stamp) return true
        verified.remove(file)
        if (hash(file) != weight.sha256 || file.lastModified() != stamp.second) return false
        verified[file] = stamp
        return true
    }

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
                matches(file, it)
            }
            if (!valid) index.value -= engine
            valid
        }
    }

    suspend fun remove(engine: SpeechManifest) = writes.withLock {
        verified.clear()
        index.value -= engine
        check(directory(engine).deleteRecursively())
    }

    suspend fun install(
        engine: SpeechManifest,
        progress: (Long) -> Unit = {},
        source: suspend (Weight) -> InputStream,
    ) = resume(engine, progress) { weight, _ -> source(weight) }

    suspend fun resume(
        engine: SpeechManifest,
        progress: (Long) -> Unit,
        free: (File) -> Long = { it.usableSpace },
        source: suspend (Weight, Long) -> InputStream,
    ) = writes.withLock {
        if (installed(engine)) return@withLock
        val stage = root.resolve(".incoming-${engine.id}-${engine.version}")
        check(stage.isDirectory || stage.mkdirs())
        val remaining = engine.files.sumOf { it.size - stage.resolve(it.name).length() }
        check(free(stage) >= remaining + 64L * 1024 * 1024) { "speech.space" }
        var total = 0L
        for (weight in engine.files) {
            val file = stage.resolve(weight.name)
            transfer(file, weight, source) { progress(total + it) }
            total += weight.size
            progress(total)
        }
        currentCoroutineContext().ensureActive()
        publish(engine, stage)
    }

    private suspend fun transfer(
        file: File,
        weight: Weight,
        source: suspend (Weight, Long) -> InputStream,
        progress: (Long) -> Unit,
    ) {
        if (file.length() < weight.size) {
            source(weight, file.length()).use { input ->
                input.interruptibleCopy { copyWeight(input, file, weight.size, progress) }
            }
        }
        if (file.length() != weight.size || file.sha256() != weight.sha256) {
            file.delete()
            error("Invalid speech weight")
        }
    }

    private fun publish(engine: SpeechManifest, stage: File) {
        verified.clear()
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
    java.io.FileOutputStream(file, true).use { output ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = file.length()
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
