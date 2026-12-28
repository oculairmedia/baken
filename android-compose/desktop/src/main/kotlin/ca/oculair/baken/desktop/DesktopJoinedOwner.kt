package ca.oculair.baken.desktop

import ca.oculair.baken.data.node.core.CoreSliceLaunch
import ca.oculair.baken.data.node.joinwriter.startJoinedDesktopOwner
import ca.oculair.baken.desktop.runtime.DesktopLettaCodeRuntimeLocator
import java.io.File

internal fun startOptionalJoinedOwner(): AutoCloseable? {
    val config = System.getProperty("baken.joinedOwner.config") ?: return null
    val owner = startJoinedDesktopOwner(
        File(config),
        runtime = { DesktopLettaCodeRuntimeLocator.locate()?.let { it.nodeExecutable to it.lettaEntryPoint } },
        library = { CoreSliceLaunch.fromSystem().library },
    ) { System.err.println("[JoinedOwner] $it") }
    return owner?.let(::closeJoinedOwnerOnShutdown)
}

/** The window loop may not return when shutdown starts outside Compose. */
internal fun closeJoinedOwnerOnShutdown(owner: AutoCloseable): AutoCloseable {
    val closeOnce = JoinedOwnerShutdown(owner)
    val runtime = Runtime.getRuntime()
    val hook = Thread(closeOnce, "joined-desktop-shutdown")
    runCatching { runtime.addShutdownHook(hook) }.onFailure { closeOnce.run() }
    return AutoCloseable {
        // Keep the hook registered until normal close completes.
        try {
            closeOnce.run()
        } finally {
            runCatching { runtime.removeShutdownHook(hook) }
        }
    }
}

internal class JoinedOwnerShutdown(private val owner: AutoCloseable) : Runnable {
    private var closed = false

    @Synchronized
    override fun run() {
        if (closed) return
        closed = true
        owner.close()
    }
}
