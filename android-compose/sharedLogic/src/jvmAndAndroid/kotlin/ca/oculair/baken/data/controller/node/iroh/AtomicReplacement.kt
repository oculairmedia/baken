package ca.oculair.baken.data.controller.node.iroh

import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

private fun isWindows(): Boolean = System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true)

internal fun replaceAtomically(source: Path, target: Path, windows: Boolean = isWindows()) {
    retryAtomicReplacement(windows) { Files.move(source, target, REPLACE_EXISTING, ATOMIC_MOVE) }
}

internal fun retryAtomicReplacement(
    windows: Boolean,
    pause: (Long) -> Unit = Thread::sleep,
    move: () -> Unit,
) {
    var original: FileSystemException? = null
    // Bound total requested sleep to 1,975 ms.
    for (delay in longArrayOf(25, 50, 100, 200, 400, 400, 400, 400, 0)) {
        try {
            return move()
        } catch (failure: FileSystemException) {
            if (!windows || !isSharingRefusal(failure)) throw failure
            val first = original ?: failure.also { original = it }
            if (first !== failure) first.addSuppressed(failure)
            if (delay == 0L) throw first
            try {
                pause(delay)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                first.addSuppressed(interrupted)
                throw first
            }
        }
    }
}

private fun isSharingRefusal(failure: FileSystemException): Boolean = failure is AccessDeniedException ||
    failure.reason?.let {
        it.contains("being used by another process", ignoreCase = true) || it.equals("sharing violation", ignoreCase = true)
    } == true

/** As with use(), a cleanup failure must not replace the primary failure. */
internal inline fun withReplacementTemp(temp: Path, write: () -> Unit) {
    var primary: Throwable? = null
    try {
        write()
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        try {
            Files.deleteIfExists(temp)
        } catch (cleanup: Exception) {
            if (primary == null) throw cleanup
            primary.addSuppressed(cleanup)
        }
    }
}
