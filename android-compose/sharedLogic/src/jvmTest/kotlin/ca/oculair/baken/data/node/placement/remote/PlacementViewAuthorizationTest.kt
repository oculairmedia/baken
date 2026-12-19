package ca.oculair.baken.data.node.placement.remote

import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals

class PlacementViewAuthorizationTest {
    @Test
    fun nodePlacementViewUsesChatReadWhileMutationsStayAdminFull() {
        assertEquals(
            IrohPeerCapabilities.CHAT_READ,
            IrohPeerCapabilities.forAdminMethod(NODE_PLACEMENT_VIEW),
        )
        assertEquals(
            IrohPeerCapabilities.ADMIN_FULL,
            IrohPeerCapabilities.forAdminMethod("node.agent.move"),
        )
        assertEquals(
            IrohPeerCapabilities.ADMIN_FULL,
            IrohPeerCapabilities.forAdminMethod("node.agent.adopt"),
        )
        assertEquals(
            IrohPeerCapabilities.ADMIN_FULL,
            IrohPeerCapabilities.forAdminMethod("node.agent.takeover"),
        )
    }
}
