package com.letta.mobile.desktop.startup

import com.letta.mobile.data.node.core.CoreIdentityProcess
import com.letta.mobile.data.node.core.CorePlacementGate
import com.letta.mobile.desktop.runtime.DesktopBundledRuntimeNode

/**
 * Startup work that needs no UI thread, begun from main() on its own daemon thread so it overlaps
 * creating the window and its graphics device instead of running inside the first composition on
 * the Swing EDT: the vault-encrypted settings and config, the bundled-runtime host, the notebook
 * store, and (Windows) the touch keyboard's COM setup. Each [steps] entry touches a lazy value or
 * an object initialiser the first composition would otherwise run itself; done here first, the EDT
 * finds it ready, or waits only for what is left of it. Nothing about what is built changes, only
 * the thread and the moment. Last, it starts the Rust core slice in the process [scope], hearing the
 * desktop's [signals], which is off unless the launch asks for it (`-Dbaken.coreSlice=true` or
 * `BAKEN_CORE_SLICE=1`).
 */
internal class DesktopStartupPrewarm(
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val signals: com.letta.mobile.data.node.core.PlatformSignals,
    private vararg val steps: () -> Unit,
    private val coreIdentity: CoreIdentityProcess? = null,
) : java.lang.Runnable {
    fun start() {
        Thread(this, "startup-prewarm").apply { isDaemon = true }.start()
    }

    override fun run() {
        // A failure here is not reported here: the app meets it where it first uses that piece.
        steps.forEach { step -> runCatching(step) }
        com.letta.mobile.desktop.core.DesktopCoreSliceLauncher(signals).startIfRequested(scope)
        coreIdentity?.let { core ->
            DesktopBundledRuntimeNode.placement = CorePlacementGate { core.node.value }
            core.start()
        }
    }
}
