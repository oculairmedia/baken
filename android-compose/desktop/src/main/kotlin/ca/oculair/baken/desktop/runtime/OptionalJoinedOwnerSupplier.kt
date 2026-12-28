package ca.oculair.baken.desktop.runtime

import ca.oculair.baken.data.node.core.CoreSliceLaunch
import ca.oculair.baken.data.node.joinwriter.startJoinedDesktopOwner
import java.io.File
import kotlinx.coroutines.CoroutineScope

internal object OptionalJoinedOwnerSupplier : java.util.function.Function<CoroutineScope, AutoCloseable?> {
    override fun apply(applicationScope: CoroutineScope): AutoCloseable? {
        val config = System.getProperty("baken.joinedOwner.config") ?: return null
        return startJoinedDesktopOwner(
            applicationScope,
            File(config),
            runtime = { DesktopLettaCodeRuntimeLocator.locate()?.let { it.nodeExecutable to it.lettaEntryPoint } },
            library = { CoreSliceLaunch.fromSystem().library },
        ) { System.err.println("[JoinedOwner] $it") }
    }
}
