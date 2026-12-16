package com.letta.mobile.data.canvas.mounts

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** Internal fault boundaries execute under both locks; production has no installed hook. */
internal enum class CanvasMountWriteStage {
    BEFORE_TEMP_WRITE,
    AFTER_TEMP_WRITE,
    AFTER_FILE_FORCE,
    BEFORE_REPLACE,
    AFTER_REPLACE,
    BEFORE_DIRECTORY_FORCE,
    AFTER_DIRECTORY_FORCE,
}

/**
 * Filesystem binding only. The host must keep the directory and sibling lock file stable.
 * Directory identity is not pinned: renaming/retargeting paths can redirect locking and force.
 */
internal class CanvasMountFileStore(
    localBackendDir: File,
    private val barrier: suspend (CanvasMountWriteStage) -> Unit = {},
) {
    private val backend = localBackendDir.canonicalFile.toPath()
    private val directory = backend.resolve("meridian/canvas-mounts")
    private val target = directory.resolve("v1.json")
    private val processMutex = mountFileMutexes.computeIfAbsent(target.toString()) { Mutex() }

    suspend fun <T> read(block: suspend (JsonObject) -> T): T = locked { block(load()) }

    suspend fun <T> update(
        transform: suspend (JsonObject) -> Pair<JsonObject, T>,
        beforeReplace: suspend (T) -> Unit,
    ): T = locked {
        val (state, result) = transform(load())
        persist(state) { beforeReplace(result) }
        result
    }

    private suspend fun <T> locked(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        processMutex.withLock {
            prepareDirectory()
            FileChannel.open(directory.resolve("v1.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                acquire(channel).use {
                    currentCoroutineContext().ensureActive()
                    block()
                }
            }
        }
    }

    private fun prepareDirectory() {
        if (!Files.isDirectory(backend)) throw IOException("Canvas mount backend directory is unavailable")
        Files.createDirectories(directory)
        // Force creation of both product-state directory entries, including on a retry after failure.
        forceDirectory(backend)
        forceDirectory(directory.parent)
    }

    private suspend fun acquire(channel: FileChannel): FileLock {
        while (true) {
            currentCoroutineContext().ensureActive()
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock != null) return lock
            delay(10.milliseconds)
        }
    }

    private fun load(): JsonObject {
        val attributes = try {
            Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return emptyMountState()
        }
        if (!attributes.isRegularFile) throw IOException("Canvas mount state must be a regular file")
        val text = Files.newBufferedReader(target, Charsets.UTF_8).use { it.readText() }
        return decodeMountState(text).also { encode(it) }
    }

    private suspend fun persist(state: JsonObject, beforeReplace: suspend () -> Unit) {
        // Validate the entire serialized tree, including opaque values, before creating a temp file.
        val bytes = encode(state)
        val temp = Files.createTempFile(directory, "v1-", ".tmp")
        try {
            writeForced(temp, bytes)
            barrier(CanvasMountWriteStage.BEFORE_REPLACE)
            beforeReplace()
            currentCoroutineContext().ensureActive()
            // Atomic replacement is required: never fall back to delete/copy or a non-atomic move.
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            barrier(CanvasMountWriteStage.AFTER_REPLACE)
            barrier(CanvasMountWriteStage.BEFORE_DIRECTORY_FORCE)
            forceDirectory(directory)
            barrier(CanvasMountWriteStage.AFTER_DIRECTORY_FORCE)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    // Escaped JSON may decode to lone UTF-16 surrogates. Replacement encoding would change keys
    // and values (even collide with '?'); report malformed input rather than sanitizing any field.
    private fun encode(state: JsonObject): ByteBuffer = Charsets.UTF_8.newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .encode(CharBuffer.wrap(state.toString()))

    private suspend fun writeForced(temp: Path, bytes: ByteBuffer) {
        barrier(CanvasMountWriteStage.BEFORE_TEMP_WRITE)
        FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
            while (bytes.hasRemaining()) {
                currentCoroutineContext().ensureActive()
                channel.write(bytes)
            }
            barrier(CanvasMountWriteStage.AFTER_TEMP_WRITE)
            channel.force(true)
            barrier(CanvasMountWriteStage.AFTER_FILE_FORCE)
        }
    }
}

// Coroutine ownership, not thread ownership: two instances cannot acquire overlapping JVM locks.
// Entries live for the runtime; keys are host sidecar paths, never per-conversation/user input.
private val mountFileMutexes = ConcurrentHashMap<String, Mutex>()

private fun forceDirectory(directory: Path) {
    // Providers explicitly reporting unsupported directory channels may omit this barrier. All
    // ordinary IO failures (including access denial) propagate, rather than masquerading as success.
    try {
        FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
    } catch (_: UnsupportedOperationException) {
        // Directory force is not provided by this filesystem. File force/atomic replace still apply.
    }
}
