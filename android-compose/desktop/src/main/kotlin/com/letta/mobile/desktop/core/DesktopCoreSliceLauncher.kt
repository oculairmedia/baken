package com.letta.mobile.desktop.core

import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStore
import com.letta.mobile.data.node.core.CoreSliceLauncher
import com.letta.mobile.data.node.core.LocalAppServerRuntimeHost
import com.letta.mobile.data.node.core.PlatformSignals
import com.letta.mobile.data.node.core.TrackedRuntimeTurnControl
import com.letta.mobile.desktop.runtime.DesktopLocalAppServerClientRegistry
import com.letta.mobile.desktop.runtime.DesktopLocalRuntimeHost
import com.letta.mobile.desktop.security.DesktopIrohIdentity
import java.io.File

/**
 * The desktop's bindings for the core slice: its Iroh identity, the bundled App Server with its
 * tracked turns, [signals], backend directory and what its letta-code reports, and a store under the home
 * directory. The slice starts no agents; its host would refuse one on any other directory.
 */
internal class DesktopCoreSliceLauncher(private val signals: PlatformSignals) : CoreSliceLauncher() {
    override fun keys(): IrohSecretKeyStore = IrohSecretKeyStore { DesktopIrohIdentity.loadOrCreate() }

    override fun host(): RuntimeHost = LocalAppServerRuntimeHost(
        DesktopLocalRuntimeHost.appServer,
        runtimeInfo = DesktopCoreRuntime.info::current,
        launchBackendDir = DesktopCoreRuntime::backendDir,
        turns = TrackedRuntimeTurnControl(DesktopLocalAppServerClientRegistry.turns),
    )

    override fun signals(): PlatformSignals = signals

    override fun dataDir(): File = File(System.getProperty("user.home"), ".letta-mobile/core-slice")
}
