package com.letta.mobile.data.bakenhome

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Arrays

/**
 * Moves one file or directory tree to a new path without ever leaving the data in neither place.
 *
 * Same filesystem: one atomic rename. Otherwise: copy into a staging sibling (`<new>.baken-partial`), verify every
 * file's bytes against the source, rename the staging tree into place, and only then delete the source. A crash
 * at any point leaves either the untouched source (and possibly a partial staging tree, discarded on the next
 * attempt) or the complete new tree beside a source still being deleted, which the next attempt finishes deleting.
 *
 * [rename] and [copy] are injectable so a test can force the copy path and a copy that does not verify.
 */
class BakenTreeMover(
    private val rename: (from: Path, to: Path) -> Unit = { from, to -> Files.move(from, to, StandardCopyOption.ATOMIC_MOVE) },
    private val copy: (from: Path, to: Path) -> Unit = Companion::copyTree,
) {
    /** What [move] did. */
    enum class Outcome {
        /** The source was absent (or both were absent): nothing to do. */
        NOTHING,

        /** The source now lives at the destination. */
        MOVED,

        /** Both existed: the destination wins and the source is left untouched. */
        CONFLICT,
    }

    /** Moves [from] to [to] following the class rules. */
    fun move(from: Path, to: Path): Outcome {
        val staging = to.resolveSibling(to.fileName.toString() + PARTIAL_SUFFIX)
        val deleting = from.resolveSibling(from.fileName.toString() + DELETING_SUFFIX)
        if (exists(deleting)) return finishInterruptedMove(from, to, staging, deleting)
        if (!exists(from) || Files.isSymbolicLink(from)) {
            if (exists(staging)) deleteTree(staging)
            return Outcome.NOTHING
        }
        if (exists(to)) return Outcome.CONFLICT
        // A staging tree without a `.baken-moved` source is an unfinished copy: discard it and start again.
        if (exists(staging)) deleteTree(staging)
        Files.createDirectories(to.parent)
        if (!renamed(from, to)) copyVerifyAndDelete(from, to, staging, deleting)
        return Outcome.MOVED
    }

    /** True when [from] became [to] in one rename; false when they are on different filesystems. */
    private fun renamed(from: Path, to: Path): Boolean = try {
        rename(from, to)
        true
    } catch (_: AtomicMoveNotSupportedException) {
        false
    }

    private fun copyVerifyAndDelete(from: Path, to: Path, staging: Path, deleting: Path) {
        copy(from, staging)
        if (!sameTree(from, staging)) {
            deleteTree(staging)
            throw IOException("copy of ${from.fileName} did not verify; the source is untouched")
        }
        // From here the verified copy exists, so the source may step aside: renamed (never deleted) before the
        // copy takes its final name, so every crash point is recognisable by finishInterruptedMove.
        Files.move(from, deleting, StandardCopyOption.ATOMIC_MOVE)
        Files.move(staging, to, StandardCopyOption.ATOMIC_MOVE)
        deleteTree(deleting)
    }

    /**
     * A previous run verified its copy and renamed the source to [deleting], then stopped. The verified copy is at
     * [staging] (not yet renamed) or already at [to]; either way it completes. With no copy anywhere the source
     * goes back to [from] untouched.
     */
    private fun finishInterruptedMove(from: Path, to: Path, staging: Path, deleting: Path): Outcome {
        if (!exists(to) && exists(staging)) Files.move(staging, to, StandardCopyOption.ATOMIC_MOVE)
        if (exists(to)) {
            deleteTree(deleting)
            return Outcome.MOVED
        }
        Files.move(deleting, from, StandardCopyOption.ATOMIC_MOVE)
        return move(from, to)
    }

    private fun exists(path: Path): Boolean = Files.exists(path, LinkOption.NOFOLLOW_LINKS)

    /** Every regular file under [a] exists under [b] with the same bytes, and every link with the same target. */
    private fun sameTree(a: Path, b: Path): Boolean = Files.walk(a).use { paths ->
        paths.allMatch { path ->
            val twin = b.resolve(a.relativize(path).toString())
            when {
                Files.isSymbolicLink(path) -> Files.isSymbolicLink(twin) && Files.readSymbolicLink(path) == Files.readSymbolicLink(twin)
                Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> Files.isDirectory(twin, LinkOption.NOFOLLOW_LINKS)
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> sameBytes(path, twin)
                else -> true
            }
        }
    }

    private fun sameBytes(a: Path, b: Path): Boolean =
        Files.isRegularFile(b, LinkOption.NOFOLLOW_LINKS) && Files.size(a) == Files.size(b) &&
            Arrays.equals(Files.readAllBytes(a), Files.readAllBytes(b))

    companion object {
        /** Copies the tree at [from] to [to], keeping symlinks as links and skipping sockets and pipes. */
        fun copyTree(from: Path, to: Path) {
            Files.walkFileTree(from, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.createDirectories(to.resolve(from.relativize(dir).toString()))
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    copyEntry(file, to.resolve(from.relativize(file).toString()), attrs)
                    return FileVisitResult.CONTINUE
                }
            })
        }

        private fun copyEntry(file: Path, target: Path, attrs: BasicFileAttributes) {
            when {
                attrs.isSymbolicLink -> Files.createSymbolicLink(target, Files.readSymbolicLink(file))
                attrs.isRegularFile -> Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS)
                else -> Unit // sockets and pipes belong to a live process and are recreated by it
            }
        }

        /** A copy in progress; discarded and redone by the next attempt. */
        const val PARTIAL_SUFFIX: String = ".baken-partial"

        /** A source already copied and verified, being deleted. */
        const val DELETING_SUFFIX: String = ".baken-moved"

        /** Deletes [root] and everything under it, never following a link out of it. */
        fun deleteTree(root: Path) {
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}
