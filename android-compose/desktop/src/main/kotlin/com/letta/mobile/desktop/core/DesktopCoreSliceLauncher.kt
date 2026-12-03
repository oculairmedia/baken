package com.letta.mobile.desktop.core

import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStore
import com.letta.mobile.data.node.core.CoreSliceLauncher
import com.letta.mobile.data.node.core.NoRuntimeHost
import com.letta.mobile.desktop.security.DesktopIrohIdentity
import java.io.File

/** The desktop's bindings for the core slice: its Iroh identity, no runtime, and a store under the home directory. */
internal object DesktopCoreSliceLauncher : CoreSliceLauncher() {
    override fun keys(): IrohSecretKeyStore = IrohSecretKeyStore { DesktopIrohIdentity.loadOrCreate() }

    override fun host(): RuntimeHost = NoRuntimeHost()

    override fun dataDir(): File = File(System.getProperty("user.home"), ".letta-mobile/core-slice")
}
