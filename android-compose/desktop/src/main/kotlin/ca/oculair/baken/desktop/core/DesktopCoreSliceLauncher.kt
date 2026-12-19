package ca.oculair.baken.desktop.core

import ca.oculair.baken.core.ffi.RuntimeHost
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.data.node.core.CoreSliceLauncher
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.desktop.security.DesktopIrohIdentity
import java.io.File

/**
 * The desktop's bindings for the core slice: its Iroh identity, the bundled App Server with its
 * tracked turns, [signals], backend directory and what its letta-code reports, and a store under the home
 * directory. The slice starts no agents; its host would refuse one on any other directory.
 */
internal class DesktopCoreSliceLauncher(private val signals: PlatformSignals) : CoreSliceLauncher() {
    override fun keys(): IrohSecretKeyStore = IrohSecretKeyStore { DesktopIrohIdentity.loadOrCreate() }

    override fun host(): RuntimeHost = DesktopCoreRuntime.create().host

    override fun signals(): PlatformSignals = signals

    override fun dataDir(): File = ca.oculair.baken.data.bakenhome.BakenHome.file("core-slice")
}
