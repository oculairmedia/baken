package com.letta.mobile.data.desktop.lifecycle

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions

/** The private `.baken-desktop` directory in a backend folder, shared by [DesktopNodeClaim] and window restore. */
internal object DesktopClaimDirectory {
    /**
     * Creates or validates the private directory for [backend].
     * @throws IOException if the directory cannot be used safely.
     */
    @Throws(IOException::class)
    fun create(backend: File): Path = try {
        val directory = resolveDirectory(backend)
        createPrivateDirectory(directory)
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

    fun unavailable(): IOException = IOException("Desktop instance storage is unavailable")

    /** Owner-only [mode] where the file system has POSIX permissions; null where it has none. */
    fun permissions(path: Path, mode: String): FileAttribute<*>? =
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode))
        } else {
            null
        }

    /** A real (not linked) directory, private to this user where the file system can say so. */
    fun validate(directory: Path) {
        val attrs = Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isDirectory || attrs.isOther) throw unavailable()
        if (directory.toRealPath() != directory) throw unavailable()
        validateDirectoryMode(directory)
    }

    private fun resolveDirectory(backend: File): Path {
        if (backend.path.isBlank()) throw unavailable()
        val path = backend.toPath()
        if (!Files.isDirectory(path)) Files.createDirectories(path)
        return path.toRealPath().resolve(".baken-desktop")
    }

    private fun createPrivateDirectory(directory: Path) {
        try {
            val mode = permissions(directory, "rwx------")
            if (mode == null) Files.createDirectory(directory) else Files.createDirectory(directory, mode)
        } catch (_: FileAlreadyExistsException) {
            // Another process may have created it. Validate it just like an existing directory.
        }
    }

    private fun validateDirectoryMode(directory: Path) {
        if ("posix" !in directory.fileSystem.supportedFileAttributeViews()) return
        val mode = Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS)
        if (mode != PosixFilePermissions.fromString("rwx------")) throw unavailable()
    }
}
