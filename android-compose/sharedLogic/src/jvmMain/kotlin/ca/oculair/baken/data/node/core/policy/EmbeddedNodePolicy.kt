package ca.oculair.baken.data.node.core.policy

import ca.oculair.baken.data.node.core.MANAGED_WRITER_RESERVATION
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** The startup rules shared by the packaged JVM runtime hosts (runtime-host-v3). */
object EmbeddedNodePolicy {
    fun startDesktopCore(setting: String?, startIdentity: (() -> Unit)?, startSliceIfRequested: () -> Unit) {
        if (desktopExplicitlyOff(setting)) return
        (startIdentity ?: startSliceIfRequested)()
    }

    /** An explicit opt-out also disables legacy diagnostic activation. */
    fun desktopExplicitlyOff(setting: String?): Boolean = setting?.trim()?.lowercase() in setOf("off", "false", "0")

    /**
     * Reject a recognizable reservation on legacy paths. A missing marker does not prove the
     * backend is safe: managed launchers must select their lane independently and fail closed.
     */
    fun legacyBackendAllowed(backend: File): Boolean {
        val parent = backend.canonicalFile.parentFile ?: return true
        return Files.notExists(parent.resolve(MANAGED_WRITER_RESERVATION).toPath(), NOFOLLOW_LINKS)
    }
}
