package com.letta.mobile.data.desktop.lifecycle

import com.letta.mobile.data.runtime.supervisor.RuntimeHealth
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.SettingsTone
import dev.nucleusframework.core.runtime.DeepLinkHandler
import dev.nucleusframework.core.runtime.SingleInstanceManager
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import kotlinx.coroutines.channels.Channel

/** Claim the selected backend before prewarm can start a writer. A second launch only restores its window. */
object DesktopNodeLaunch {
    private const val MAX_LINK_BYTES = 16 * 1024
    private const val LOCK_ID = "node"
    private val restores = Channel<URI?>(Channel.BUFFERED)

    /** Instance locks of backends adopted after launch. Each stays open until process exit. */
    private val routes = HashMap<Path, FileChannel>()

    /**
     * Called once by the launcher. A restore is forwarded even when the primary has no window yet.
     * A failed lock must never fall through to a second runtime.
     */
    fun claim(backend: File, args: Array<String>): Boolean {
        val directory = DesktopNodeClaim.directory(backend)
        val config = SingleInstanceManager.Configuration(directory, LOCK_ID)
        check(config.isSafe()) { "Unsafe desktop lock directory" }
        SingleInstanceManager.configuration = config
        DeepLinkHandler.captureFromArgs(args)
        val first = SingleInstanceManager.isSingleInstance(
            onRestoreFileCreated = { DeepLinkHandler.writeUriTo(this) },
            onRestoreRequest = { restores.trySend(readLink(this)) },
        )
        if (first) check(DesktopNodeClaim.acquire(backend)) { "The local backend is busy or unavailable" }
        return first
    }

    /**
     * Claims [backend] for this running desktop after launch, as a settings change does, and routes the restore
     * requests of later launches on it to this window. Call before publishing [backend] as the launch directory:
     * otherwise the next launch takes its unused instance lock, then fails on the writer lock this process holds.
     */
    fun adopt(backend: File): Boolean = try {
        DesktopNodeClaim.acquire(backend) && route(DesktopNodeClaim.directory(backend))
    } catch (_: IOException) {
        false
    }

    private fun route(directory: Path): Boolean {
        synchronized(routes) {
            if (directory in routes || SingleInstanceManager.configuration.lockFilesDir == directory) return true
            val config = SingleInstanceManager.Configuration(directory, LOCK_ID)
            if (!config.isSafe()) return false
            val channel = FileChannel.open(config.lockFilePath, CREATE, WRITE, NOFOLLOW_LINKS)
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock == null) {
                channel.close()
                return false
            }
            try {
                watch(config)
            } catch (failed: IOException) {
                channel.close()
                throw failed
            }
            routes[directory] = channel
            Files.deleteIfExists(config.restoreRequestFilePath)
            return true
        }
    }

    // Mirrors the Nucleus watcher for the launch directory: one request file, read, delivered and removed.
    private fun watch(config: SingleInstanceManager.Configuration) {
        val service = config.lockFilesDir.fileSystem.newWatchService()
        try {
            config.lockFilesDir.register(service, ENTRY_CREATE)
        } catch (failed: IOException) {
            service.close()
            throw failed
        }
        Thread({
            service.use {
                while (true) {
                    val key = try {
                        service.take()
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    val requested = key.pollEvents().any { it.context()?.toString() == config.restoreRequestFileName }
                    if (requested) forward(config.restoreRequestFilePath)
                    if (!key.reset()) return@Thread
                }
            }
        }, "desktop-restore-route").apply { isDaemon = true }.start()
    }

    private fun forward(request: Path) {
        if (!Files.exists(request, NOFOLLOW_LINKS)) return
        restores.trySend(readLink(request))
        try {
            Files.deleteIfExists(request)
        } catch (_: IOException) {
            // A later request replaces it.
        }
    }

    private fun SingleInstanceManager.Configuration.isSafe(): Boolean =
        !Files.isSymbolicLink(lockFilePath) && !Files.isSymbolicLink(restoreRequestFilePath)

    /** Deliver on the window's own coroutine context, never the file watcher thread. */
    suspend fun collectRestores(show: () -> Unit) {
        for (link in restores) {
            show()
            if (link != null) DeepLinkHandler.deliver(link)
        }
    }

    // The restore file lives only for the duration of the watcher callback.
    private fun readLink(path: Path): URI? = try {
        Files.newInputStream(path, NOFOLLOW_LINKS).use { stream ->
            val bytes = stream.readNBytes(MAX_LINK_BYTES + 1)
            if (bytes.size > MAX_LINK_BYTES) null else bytes.decodeToString().trim().takeIf(String::isNotEmpty)?.let(::URI)
        }
    } catch (_: IOException) {
        null
    } catch (_: URISyntaxException) {
        null
    }
}

/** Actual embedded-node lifetime, reported separately from the health of the runtime it leases. */
fun localNodeStatus(running: Boolean, health: RuntimeHealth): SettingsRow.Info {
    val text = when {
        health.stoppedByUser -> "Stopped"
        health.restartPending -> "Waiting for the local runtime to restart"
        health.needsForceRestart -> "Restart the local runtime to reconnect"
        running && health.active -> "Running"
        running -> "Waiting for the local runtime"
        else -> "Idle"
    }
    val tone = when {
        health.needsForceRestart -> SettingsTone.Warning
        running && health.active -> SettingsTone.Positive
        else -> SettingsTone.Normal
    }
    return SettingsRow.Info("local-node", "This device’s node", text, tone)
}
