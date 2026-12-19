package ca.oculair.baken.data.bakenhome

import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Moves an older install's data into [BakenHome] once, at process start, before anything opens it.
 *
 * What moves (same relative layout under `~/.baken`):
 * - everything in `~/.letta-mobile` (the desktop's settings, identity, logs, local backend, runtime and node state);
 * - Baken's own folders inside letta-code's `~/.letta`: [LETTA_OWNED_BY_BAKEN]. Nothing else under `~/.letta` is
 *   touched: letta-code's settings, skills, mods and `lc-local-backend` stay where letta-code reads them.
 *
 * Rules, per entry: when only the old path exists it moves; when only the new one does there is nothing to do;
 * when both do the new one wins, the old one is left exactly as it was and a conflict is reported. A move is an
 * atomic rename when the two paths share a filesystem, otherwise [BakenTreeMover] copies, verifies and only then
 * deletes. Each old path is then replaced by a symlink to its new home for one release (best effort; Windows
 * without symlink rights keeps no link), so a rolled-back build and host configuration that still names an old
 * path, such as the App Server's mailbox wake paths under `~/.letta/iroh`, keep working.
 *
 * Idempotent and crash-safe: the whole run holds a lock in `~/.baken`, every step can be repeated after a crash
 * at any point, and [MARKER] is written only after the last entry, so a finished migration never runs again.
 */
class BakenHomeMigration(
    private val home: File = File(BakenHome.userHome()),
    private val mover: BakenTreeMover = BakenTreeMover(),
    private val links: (link: Path, target: Path) -> Unit = { link, target -> Files.createSymbolicLink(link, target) },
) {
    /** What one run did. [alreadyDone] means the marker was present and nothing was examined. */
    data class Report(
        val moved: List<String> = emptyList(),
        val conflicts: List<String> = emptyList(),
        val alreadyDone: Boolean = false,
    )

    private val root: Path = File(home, BakenHome.DIRECTORY).toPath()
    private val legacyClientRoot: Path = File(home, LEGACY_CLIENT_DIRECTORY).toPath()
    private val lettaRoot: Path = File(home, LETTA_DIRECTORY).toPath()

    /** Runs the migration; returns what it did. Throws only when `~/.baken` itself cannot be created or locked. */
    fun run(): Report {
        if (Files.exists(root.resolve(MARKER))) return Report(alreadyDone = true)
        val renamedWhole = renameLegacyClientRoot()
        Files.createDirectories(root)
        return FileChannel.open(root.resolve(LOCK), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use { underLock(renamedWhole) }
        }
    }

    private fun underLock(renamedWhole: Boolean): Report {
        if (Files.exists(root.resolve(MARKER))) return Report(alreadyDone = true)
        val moved = mutableListOf<String>()
        val conflicts = mutableListOf<String>()
        if (renamedWhole) moved += LEGACY_CLIENT_DIRECTORY
        entries().forEach { (old, new) -> migrateEntry(old, new, moved, conflicts) }
        retireLegacyClientRoot()
        Files.writeString(root.resolve(MARKER), "moved=${moved.joinToString(",")}\nconflicts=${conflicts.joinToString(",")}\n")
        val report = Report(moved, conflicts)
        Telemetry.event(TAG, "migration.done", "moved" attr moved.size, "conflicts" attr conflicts.size)
        return report
    }

    /**
     * The fast path for a desktop install: `~/.letta-mobile` becomes `~/.baken` in one rename when `~/.baken` does
     * not exist yet. Both live in the home directory, so this is always the same filesystem.
     */
    private fun renameLegacyClientRoot(): Boolean {
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS) || !Files.exists(legacyClientRoot, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        return try {
            Files.move(legacyClientRoot, root, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            leaveLink(legacyClientRoot, root)
            true
        } catch (_: IOException) {
            false // another process got there first, or the rename is refused: the per-entry merge takes over
        }
    }

    /** Every (old, new) pair still to consider: each child of `~/.letta-mobile`, then Baken's folders in `~/.letta`. */
    private fun entries(): List<Pair<Path, Path>> {
        val client = if (Files.isDirectory(legacyClientRoot, LinkOption.NOFOLLOW_LINKS)) {
            Files.list(legacyClientRoot).use { children -> children.sorted().collect(java.util.stream.Collectors.toList()) }
                .map { it to root.resolve(it.fileName.toString()) }
        } else {
            emptyList()
        }
        return client + LETTA_OWNED_BY_BAKEN.map { lettaRoot.resolve(it) to root.resolve(it) }
    }

    private fun migrateEntry(old: Path, new: Path, moved: MutableList<String>, conflicts: MutableList<String>) {
        val name = root.relativize(new).toString()
        when (mover.move(old, new)) {
            BakenTreeMover.Outcome.MOVED -> {
                moved += name
                if (old.parent != legacyClientRoot) leaveLink(old, new)
            }
            BakenTreeMover.Outcome.CONFLICT -> {
                conflicts += name
                Telemetry.event(TAG, "migration.conflict", "entry" attr name, level = Telemetry.Level.WARN)
            }
            BakenTreeMover.Outcome.NOTHING -> Unit
        }
    }

    /** Once every child has left `~/.letta-mobile`, the empty folder becomes a link to `~/.baken`. */
    private fun retireLegacyClientRoot() {
        if (!Files.isDirectory(legacyClientRoot, LinkOption.NOFOLLOW_LINKS)) return
        val empty = Files.list(legacyClientRoot).use { it.findFirst().isEmpty }
        if (!empty) return
        Files.delete(legacyClientRoot)
        leaveLink(legacyClientRoot, root)
    }

    private fun leaveLink(old: Path, new: Path) {
        if (Files.exists(old, LinkOption.NOFOLLOW_LINKS)) return
        try {
            links(old, new.toAbsolutePath())
        } catch (failure: IOException) {
            linkUnavailable(old, failure)
        } catch (failure: UnsupportedOperationException) {
            linkUnavailable(old, failure)
        }
    }

    private fun linkUnavailable(old: Path, failure: Exception) {
        Telemetry.event(
            TAG, "migration.link_unavailable",
            "entry" attr old.fileName.toString(), "error" attr failure.javaClass.simpleName,
            level = Telemetry.Level.WARN,
        )
    }

    companion object {
        /** The desktop's data directory before the rebrand. */
        const val LEGACY_CLIENT_DIRECTORY: String = ".letta-mobile"

        /** letta-code's home; only [LETTA_OWNED_BY_BAKEN] in it are Baken's. */
        const val LETTA_DIRECTORY: String = ".letta"

        /**
         * Baken's own folders inside `~/.letta`. Checked against letta-code 0.34.98, which reads none of them:
         * canvas boards and their delivery queue, the host canvas relay, mascot stills, installed plugins, the
         * Iroh agent identities, address book and mailbox, the `meridian` tools endpoint and the swarm CLI profile.
         */
        val LETTA_OWNED_BY_BAKEN: List<String> =
            listOf("canvas", "canvas-relay", "mascot-stills", "plugins", "iroh", "meridian", "meridian-cli")

        /** Written last; its presence means the migration finished on this machine. */
        const val MARKER: String = ".migrated-from-letta-mobile"

        private const val LOCK = ".migration.lock"
        private const val TAG = "BakenHome"

        /**
         * Runs the migration for the current user before anything opens `~/.baken`, reporting to stderr (telemetry
         * may not be installed yet) instead of throwing: a failure leaves the old data in place and must not stop
         * startup.
         */
        fun runAtStartup(migration: BakenHomeMigration = BakenHomeMigration()): Report {
            val report = try {
                migration.run()
            } catch (failure: IOException) {
                return failed(failure)
            } catch (failure: java.io.UncheckedIOException) {
                return failed(failure)
            }
            if (report.moved.isNotEmpty()) System.err.println("[baken] moved to ~/.baken: ${report.moved.joinToString()}")
            if (report.conflicts.isNotEmpty()) {
                System.err.println("[baken] kept ~/.baken and left the old copy in place for: ${report.conflicts.joinToString()}")
            }
            return report
        }

        private fun failed(failure: Exception): Report {
            System.err.println("[baken] data migration to ~/.baken failed (${failure.javaClass.simpleName}); old data left in place")
            Telemetry.event(TAG, "migration.failed", "error" attr failure.javaClass.simpleName, level = Telemetry.Level.ERROR)
            return Report()
        }

        /**
         * [path] rewritten into `~/.baken` when it names something the migration moved (a stored setting from before
         * the move, such as a custom local backend folder inside `~/.letta-mobile`); any other path unchanged.
         */
        fun relocate(path: String, home: String = BakenHome.userHome()): String {
            val absolute = File(path).absoluteFile.toPath().normalize()
            val homePath = File(home).absoluteFile.toPath().normalize()
            val newRoot = homePath.resolve(BakenHome.DIRECTORY)
            val legacy = homePath.resolve(LEGACY_CLIENT_DIRECTORY)
            if (absolute.startsWith(legacy)) return newRoot.resolve(legacy.relativize(absolute)).toString()
            val letta = homePath.resolve(LETTA_DIRECTORY)
            if (LETTA_OWNED_BY_BAKEN.none { absolute.startsWith(letta.resolve(it)) }) return path
            return newRoot.resolve(letta.relativize(absolute)).toString()
        }
    }
}
