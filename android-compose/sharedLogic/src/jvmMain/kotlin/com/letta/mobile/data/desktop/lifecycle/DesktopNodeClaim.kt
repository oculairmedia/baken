package com.letta.mobile.data.desktop.lifecycle

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions

/** Process-lifetime desktop ownership of each backend, independent of window and session lifetimes. */
object DesktopNodeClaim {
    // One owner for the entire JVM. Sessions and windows may come and go while the process
    // still owns a backend. A second registry could release a POSIX lock by closing another descriptor.
    private val process = ProcessClaims()

    /** Returns true when this process holds [backend]. Busy or inaccessible storage returns false. */
    fun acquire(backend: File): Boolean = try {
        process.hold(directory(backend).resolve("writer.lock"))
    } catch (_: OverlappingFileLockException) {
        false
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }

    /**
     * Creates or validates the private directory shared by the desktop claim and window restore.
     * @throws IOException if the directory cannot be used safely.
     */
    @Throws(IOException::class)
    fun directory(backend: File): Path = try {
        if (backend.path.isBlank()) throw unavailable()
        val path = backend.toPath()
        if (!Files.isDirectory(path)) Files.createDirectories(path)
        val directory = path.toRealPath().resolve(".baken-desktop")
        try {
            Files.createDirectory(directory, *permissions(directory, "rwx------"))
        } catch (_: FileAlreadyExistsException) {
            // Another process may have created it. Validate it just like an existing directory.
        }
        validate(directory)
        directory
    } catch (_: IOException) {
        throw unavailable()
    } catch (_: InvalidPathException) {
        throw unavailable()
    } catch (_: SecurityException) {
        throw unavailable()
    } catch (_: UnsupportedOperationException) {
        throw unavailable()
    }

    private fun unavailable() = IOException("Desktop instance storage is unavailable")

    private fun permissions(path: Path, mode: String): Array<FileAttribute<*>> =
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode)))
        } else {
            emptyArray()
        }

    private fun validate(directory: Path) {
        val attrs = Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isDirectory || attrs.isOther || directory.toRealPath() != directory) throw unavailable()
        if ("posix" in directory.fileSystem.supportedFileAttributeViews()) {
            val mode = Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS)
            if (mode != PosixFilePermissions.fromString("rwx------")) throw unavailable()
        }
    }

    /** Each live file lock keeps its channel open until process exit. */
    private class ProcessClaims {
        private class Claim(val lock: FileLock, val identity: BasicFileAttributes)

        private val claims = mutableMapOf<Path, Claim>()

        @Synchronized
        fun hold(path: Path): Boolean {
            val before = identity(path)
            claims[path]?.let { return it.lock.isValid && it.identity.matches(before) }
            val channel = open(path)
            try {
                val lock = channel.tryLock() ?: return false
                validate(path.parent)
                val after = identity(path) ?: throw unavailable()
                if (before != null && !before.matches(after)) throw unavailable()
                claims[path] = Claim(lock, after)
                return true
            } finally {
                if (path !in claims) channel.close()
            }
        }
    }

    // File keys are provider-specific. Compare the original keys directly, using creation
    // time only when neither snapshot has a key.
    private fun BasicFileAttributes.matches(other: BasicFileAttributes?): Boolean {
        if (other == null) return false
        val key = fileKey()
        val candidate = other.fileKey()
        return if (key == null && candidate == null) creationTime() == other.creationTime() else key == candidate
    }

    private fun identity(path: Path): BasicFileAttributes? = try {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isRegularFile || attrs.isOther) throw unavailable()
        // A hard link from another backend would let closing its descriptor unlock this one.
        if ("unix" in path.fileSystem.supportedFileAttributeViews() &&
            Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) != 1
        ) throw unavailable()
        attrs
    } catch (_: NoSuchFileException) {
        null
    }

    private fun open(path: Path): FileChannel {
        val options = setOf<OpenOption>(CREATE, WRITE, NOFOLLOW_LINKS)
        val attributes = permissions(path, "rw-------")
        // Where supported, open each child relative to a directory handle to avoid following
        // a substituted directory link between validation and the final open.
        Files.newDirectoryStream(path.parent.parent).use { root ->
            if (root is SecureDirectoryStream<Path>) {
                root.newDirectoryStream(path.parent.fileName, NOFOLLOW_LINKS).use { directory ->
                    val channel = directory.newByteChannel(path.fileName, options, *attributes)
                    if (channel is FileChannel) return channel
                    channel.close()
                    throw unavailable()
                }
            }
            return FileChannel.open(path, options, *attributes)
        }
    }
}
