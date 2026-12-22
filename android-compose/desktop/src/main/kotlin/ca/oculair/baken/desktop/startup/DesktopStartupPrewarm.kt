package ca.oculair.baken.desktop.startup

import ca.oculair.baken.data.node.core.CoreIdentityProcess
import ca.oculair.baken.data.node.core.policy.EmbeddedNodePolicy
import ca.oculair.baken.desktop.runtime.DesktopBundledRuntimeNode

/**
 * Startup work that needs no UI thread, begun from main() on its own daemon thread so it overlaps
 * creating the window and its graphics device instead of running inside the first composition on
 * the Swing EDT: the vault-encrypted settings and config, the bundled-runtime host, the notebook
 * store, and (Windows) the touch keyboard's COM setup. Each [steps] entry touches a lazy value or
 * an object initialiser the first composition would otherwise run itself; done here first, the EDT
 * finds it ready, or waits only for what is left of it. Nothing about what is built changes, only
 * the thread and the moment. Last, it starts the selected lifecycle or diagnostic slice in the
 * process [scope], hearing the desktop's [signals].
 */
internal class DesktopStartupPrewarm(
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val signals: ca.oculair.baken.data.node.core.PlatformSignals,
    private vararg val steps: () -> Unit,
    private val coreIdentity: CoreIdentityProcess? = null,
) : java.lang.Runnable {
    fun start() {
        Thread(this, "startup-prewarm").apply { isDaemon = true }.start()
    }

    override fun run() {
        // A failure here is not reported here: the app meets it where it first uses that piece.
        steps.forEach { step -> runCatching(step) }
        startDesktopCore(
            System.getProperty("baken.coreNode") ?: System.getenv("BAKEN_CORE_NODE"),
            coreIdentity?.let { core ->
                {
                    DesktopBundledRuntimeNode.placement = core.placementGate
                    core.start()
                }
            },
        ) { ca.oculair.baken.desktop.core.DesktopCoreSliceLauncher(signals).startIfRequested(scope) }
    }
}

internal fun startDesktopCore(setting: String?, startIdentity: (() -> Unit)?, startSliceIfRequested: () -> Unit) {
    if (EmbeddedNodePolicy.desktopExplicitlyOff(setting)) return
    (startIdentity ?: startSliceIfRequested)()
}
