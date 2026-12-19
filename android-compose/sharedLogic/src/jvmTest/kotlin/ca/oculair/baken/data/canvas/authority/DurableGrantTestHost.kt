package ca.oculair.baken.data.canvas.authority

import ca.oculair.baken.data.hoststate.HostDirectoryDurability
import org.junit.Assume.assumeTrue

internal fun assumeDurableGrantHost() {
    assumeTrue(
        "This test needs a durable notebook grant store; Windows cannot confirm directory durability",
        HostDirectoryDurability.supported(),
    )
}
