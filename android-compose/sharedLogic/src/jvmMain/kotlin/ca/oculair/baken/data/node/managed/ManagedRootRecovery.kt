package ca.oculair.baken.data.node.managed

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest

internal class ManagedRootRecovery(private val files: ManagedRootFiles, private val enabled: Boolean) {
    private val recoveryStore = files.root.resolve("recovery-store-v1")
    private val recoveryChild = files.root.resolve("recovery-child-v1")

    fun checkpointStart() {
        if (!enabled) return
        Files.deleteIfExists(recoveryChild)
        replace(recoveryStore, recoveryIdentity(allowAbsent = files.spec.mode == ManagedRootMode.PROVISION))
    }

    fun recover(): Boolean {
        check(enabled) {
            "Previous managed generation did not stop cleanly"
        }
        recoveryChildIdentity()?.verifyScope()
        check(files.isOpen()) { "Managed root is not open" }
        verifyChildStopped()
        val matches = runCatching {
            files.read(recoveryStore, MAX_RECORD).decodeToString() == recoveryIdentity(allowAbsent = true)
        }.getOrElse { throw IllegalStateException("Cannot verify managed store identity", it) }
        check(matches) { "Managed store identity changed" }
        Files.deleteIfExists(files.clean)
        files.sync()
        return true
    }

    fun verifyChildStopped(sealing: Boolean = false) {
        if (!enabled) return
        if (sealing) recoveryChildIdentity()?.verifyScope()
        val stopped = runCatching {
            recoveryChildIdentity()?.isGone() != false
        }.getOrElse { throw IllegalStateException("Cannot verify managed child exit: ${it.message}", it) }
        check(stopped) { "Managed child or session is still live" }
    }

    private fun recoveryChildIdentity(): ManagedChildIdentity? {
        if (Files.notExists(recoveryChild, NOFOLLOW_LINKS)) return null
        return runCatching { ManagedChildIdentity.parse(files.read(recoveryChild, MAX_RECORD).decodeToString()) }
            .getOrElse { throw IllegalStateException("Cannot read managed child identity", it) }
    }

    fun recordChild(child: Process) {
        if (enabled) replace(recoveryChild, ManagedChildIdentity.capture(child.pid()).encode())
    }

    fun checkpointStore() {
        if (!enabled) return
        val previous = files.read(recoveryStore, MAX_RECORD).decodeToString()
        val current = recoveryIdentity(allowAbsent = false)
        if (previous == current) return
        // REOPEN can resume a genesis checkpoint after a crash before the store existed.
        check(previous.startsWith("uninitialized\n")) {
            "Managed store was replaced"
        }
        replace(recoveryStore, current)
    }

    fun verifyStore(identity: String) {
        // Roots without recovery have no checkpoint; keep sealing their current store identity.
        if (!enabled) return
        check(files.read(recoveryStore, MAX_RECORD).decodeToString() == "initialized\n$identity") {
            "Managed store was replaced"
        }
    }

    private fun recoveryIdentity(allowAbsent: Boolean): String {
        val core = files.root.resolve("core")
        if (allowAbsent && Files.notExists(core, NOFOLLOW_LINKS)) {
            val bootstrap = files.read(files.spec.membership.toPath(), MAX_BOOTSTRAP)
            val digest = MessageDigest.getInstance("SHA-256").digest(bootstrap).toHexString()
            return "uninitialized\n${files.fileIdentity(files.backend, directory = true)}\n$digest"
        }
        return "initialized\n${files.storeIdentity()}"
    }

    private fun replace(path: Path, value: String) {
        val staging = path.resolveSibling("${path.fileName}.next")
        Files.deleteIfExists(staging)
        files.write(staging, value)
        Files.move(staging, path, ATOMIC_MOVE, REPLACE_EXISTING)
        files.sync()
    }

    private companion object {
        const val MAX_BOOTSTRAP = 1024L * 1024
        const val MAX_RECORD = 16L * 1024
    }
}
