package ca.oculair.baken.architecture.fixtures.carrier.shell

import ca.oculair.baken.architecture.fixtures.carrier.spi.NodeCarrier

class Shell(private val carrier: NodeCarrier) {
    fun attach(): String = carrier.dial()
}
