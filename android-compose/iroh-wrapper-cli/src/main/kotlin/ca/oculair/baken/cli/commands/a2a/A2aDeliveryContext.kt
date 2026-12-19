package ca.oculair.baken.cli.commands.a2a

import ca.oculair.baken.data.controller.node.iroh.LocalBackendAdminStore
import ca.oculair.baken.data.transport.iroh.IrohAgentMessage

/** Dependencies shared by the inbox routing and creation paths. */
internal class A2aDeliveryContext(
    val store: LocalBackendAdminStore? = null,
    val onAccepted: (IrohAgentMessage, String) -> Unit = { _, _ -> },
)
