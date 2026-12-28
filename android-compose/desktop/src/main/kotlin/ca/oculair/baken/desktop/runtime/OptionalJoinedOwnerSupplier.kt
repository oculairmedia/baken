package ca.oculair.baken.desktop.runtime

import ca.oculair.baken.data.node.core.CoreSliceLaunch
import ca.oculair.baken.data.node.joinwriter.startJoinedDesktopOwner
import java.io.File
import java.util.function.Supplier

internal object OptionalJoinedOwnerSupplier : Supplier<AutoCloseable?> {
    override fun get(): AutoCloseable? {
        val config = System.getProperty("baken.joinedOwner.config") ?: return null
        return startJoinedDesktopOwner(
            File(config),
            runtime = { DesktopLettaCodeRuntimeLocator.locate()?.let { it.nodeExecutable to it.lettaEntryPoint } },
            library = { CoreSliceLaunch.fromSystem().library },
        ) { System.err.println("[JoinedOwner] $it") }
    }
}
