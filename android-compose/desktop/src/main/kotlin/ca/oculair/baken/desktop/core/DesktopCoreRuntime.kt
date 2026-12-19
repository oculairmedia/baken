package ca.oculair.baken.desktop.core

import ca.oculair.baken.data.node.core.AppServerTurnLedger
import ca.oculair.baken.data.node.core.CoreNodeRuntime
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.desktop.runtime.DesktopLettaCodeRuntimeLocator
import ca.oculair.baken.desktop.runtime.DesktopLocalAppServerClientRegistry
import ca.oculair.baken.desktop.runtime.DesktopLocalRuntimeHost
import ca.oculair.baken.desktop.runtime.DesktopRuntimeLaunchPreference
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

    override fun runtimeProfileDirectory(): File = ca.oculair.baken.data.bakenhome.BakenHome.file("runtime/model-profiles")

    /** The core node's runtime; from now on every App Server spawn gets this node's profile files (RH-12a). */
    fun activate(): CoreNodeRuntime = create().also { DesktopRuntimeLaunchPreference.coreRuntime = this }
}
