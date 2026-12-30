package ca.oculair.baken.data.node

import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.node.carrier.device.DeviceCarrier
import ca.oculair.baken.data.node.carrier.iroh.IrohDeviceCarrier

internal val deviceCarrier: DeviceCarrier<IrohNodeProtocolHandler> = IrohDeviceCarrier
