package ca.oculair.baken.data.node

import ca.oculair.baken.data.node.carrier.HOLDER_TURNS
import ca.oculair.baken.data.node.carrier.iroh.irohDeviceJoinHandler
import ca.oculair.baken.data.node.carrier.iroh.irohHolderHandler
import ca.oculair.baken.data.node.devicejoin.DEVICE_JOIN
import ca.oculair.baken.data.node.devicejoin.DEVICE_RESUME
import ca.oculair.baken.data.node.managed.ManagedJoinService

internal val ManagedJoinService.handlers get() = listOf(
    joinHandler(DEVICE_JOIN), joinHandler(DEVICE_RESUME),
    irohHolderHandler({ authorizes(HOLDER_TURNS, it) }, ::serveHolder),
)

private fun ManagedJoinService.joinHandler(protocol: String) = irohDeviceJoinHandler(
    protocol, opensStream = protocol == DEVICE_JOIN, authorized = { authorizes(protocol, it) },
) { serveJoin(protocol, it) }
