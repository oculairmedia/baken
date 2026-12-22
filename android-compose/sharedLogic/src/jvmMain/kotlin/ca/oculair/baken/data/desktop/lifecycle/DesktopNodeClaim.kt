package ca.oculair.baken.data.desktop.lifecycle

import ca.oculair.baken.data.node.core.policy.EmbeddedNodePolicy
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute

/** Process-lifetime desktop ownership of each backend, independent of window and session lifetimes. */
object DesktopNodeClaim {
    /** Why a backend folder cannot be claimed: another desktop holds it, or it cannot be locked. */
    const val BUSY_MESSAGE = "This folder is in use by another desktop or cannot be locked."

    // One owner for the entire JVM. Sessions and windows may come and go while the process
    // still owns a backend. A second registry could release a POSIX lock by closing another descriptor.
    private val process = ProcessClaims()

    /**
     * Returns true when this process holds [backend]. Busy or inaccessible storage returns false.
     *
     * The claim lasts until the process exits, so an update must not start its replacement while this process still
     * runs: the replacement could not claim the backend and would exit, leaving the old version running. Holding a
     * claim therefore selects the updater's exit-before-relaunch handoff.
     */
    fun acquire(backend: File): Boolean = try {
        process.hold(directory(backend).resolve("writer.lock")).also { held ->
            if (held) System.setProperty(HOT_UPDATE_DISABLED, "true")
        }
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
    fun directory(backend: File): Path {
        if (!EmbeddedNodePolicy.legacyBackendAllowed(backend)) throw DesktopClaimDirectory.unavailable()
        return DesktopClaimDirectory.create(backend)
    }

    /** Nucleus's switch from the Windows hot handoff to its exit-before-relaunch install. */
    internal const val HOT_UPDATE_DISABLED = "nucleus.updater.hotUpdate.disabled"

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
                DesktopClaimDirectory.validate(path.parent)
                val after = identity(path) ?: throw DesktopClaimDirectory.unavailable()
                if (before != null && !before.matches(after)) throw DesktopClaimDirectory.unavailable()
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
        if (!attrs.isRegularFile || attrs.isOther) throw DesktopClaimDirectory.unavailable()
        validateLinkCount(path)
        attrs
    } catch (_: NoSuchFileException) {
        null
    }

    // A hard link from another backend would let closing its descriptor unlock this one.
    private fun validateLinkCount(path: Path) {
        if ("unix" !in path.fileSystem.supportedFileAttributeViews()) return
        if (Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) != 1) throw DesktopClaimDirectory.unavailable()
    }

    private fun open(path: Path): FileChannel {
        val options = setOf<OpenOption>(CREATE, WRITE, NOFOLLOW_LINKS)
        val mode = DesktopClaimDirectory.permissions(path, "rw-------")
        // Where supported, open each child relative to a directory handle to avoid following
        // a substituted directory link between validation and the final open.
        Files.newDirectoryStream(path.parent.parent).use { root ->
            if (root !is SecureDirectoryStream<Path>) {
                return if (mode == null) FileChannel.open(path, options) else FileChannel.open(path, options, mode)
            }
            return root.newDirectoryStream(path.parent.fileName, NOFOLLOW_LINKS).use { directory ->
                directory.openLock(path.fileName, options, mode)
            }
        }
    }

    private fun SecureDirectoryStream<Path>.openLock(
        name: Path,
        options: Set<OpenOption>,
        mode: FileAttribute<*>?,
    ): FileChannel {
        val channel = if (mode == null) newByteChannel(name, options) else newByteChannel(name, options, mode)
        if (channel is FileChannel) return channel
        channel.close()
        throw DesktopClaimDirectory.unavailable()
    }
}
