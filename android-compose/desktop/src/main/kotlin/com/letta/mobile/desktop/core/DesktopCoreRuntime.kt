package com.letta.mobile.desktop.core

import com.letta.mobile.data.node.core.AppServerTurnLedger
import com.letta.mobile.data.node.core.CoreNodeRuntime
import com.letta.mobile.data.node.core.runtime.CoreNodeRuntimeBindings
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import com.letta.mobile.desktop.runtime.DesktopLettaCodeRuntimeLocator
import com.letta.mobile.desktop.runtime.DesktopLocalAppServerClientRegistry
import com.letta.mobile.desktop.runtime.DesktopLocalRuntimeHost
import com.letta.mobile.desktop.runtime.DesktopRuntimeLaunchPreference
import java.io.File

/**
 * The desktop's bindings for its core node's runtime (runtime-host-v1 RH-1): the bundled App Server,
 * the turns the desktop's chat runs on it, its backend directory and the bundled letta-code.
 */
internal object DesktopCoreRuntime : CoreNodeRuntimeBindings() {
    override val appServer: LocalAppServerHost get() = DesktopLocalRuntimeHost.appServer

    override val turns: AppServerTurnLedger get() = DesktopLocalAppServerClientRegistry.turns

    override fun patchStatusFile(): File = DesktopLocalRuntimeHost.runtimePatchStatusFile

    override fun backendDir(): File = DesktopLocalRuntimeHost.backendDirectory()

    override fun lettaEntryPoint(): File? = DesktopLettaCodeRuntimeLocator.locate()?.lettaEntryPoint

    override fun launchWorkingDirectory(): File? = DesktopRuntimeLaunchPreference.currentContext().workingDirectory

    // The App Server inherits this process's environment, overridden by the launch preferences.
    override fun launchEnvironment(): Map<String, String> =
        System.getenv() + DesktopRuntimeLaunchPreference.currentContext().environment

    override fun runtimeProfileDirectory(): File = File(System.getProperty("user.home"), ".letta-mobile/runtime/model-profiles")

    /** The core node's runtime; from now on every App Server spawn gets this node's profile files (RH-12a). */
    fun activate(): CoreNodeRuntime = create().also { DesktopRuntimeLaunchPreference.profileEnvironment = ::profileLaunchEnvironment }
}
