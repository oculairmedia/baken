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
import java.nio.file.Path
import kotlinx.coroutines.channels.Channel

/** Claim the selected backend before prewarm can start a writer. A second launch only restores its window. */
object DesktopNodeLaunch {
    private const val MAX_LINK_BYTES = 16 * 1024
    private val restores = Channel<URI?>(Channel.BUFFERED)

    /**
     * Called once by the launcher. A restore is forwarded even when the primary has no window yet.
     * A failed lock must never fall through to a second runtime.
     */
    fun claim(backend: File, args: Array<String>): Boolean {
        val directory = DesktopNodeClaim.directory(backend)
        val config = SingleInstanceManager.Configuration(directory, "node")
        check(!Files.isSymbolicLink(config.lockFilePath) && !Files.isSymbolicLink(config.restoreRequestFilePath)) {
            "Unsafe desktop lock directory"
        }
        SingleInstanceManager.configuration = config
        DeepLinkHandler.captureFromArgs(args)
        val first = SingleInstanceManager.isSingleInstance(
            onRestoreFileCreated = { DeepLinkHandler.writeUriTo(this) },
            onRestoreRequest = { restores.trySend(readLink(this)) },
        )
        if (first) check(DesktopNodeClaim.acquire(backend)) { "The local backend is busy or unavailable" }
        return first
    }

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
