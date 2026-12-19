package ca.oculair.baken.architecture.fixtures.carrier.leak

import ca.oculair.baken.architecture.fixtures.carrier.spi.LoopCarrier

class LeakyShell {
    fun attach(): String = LoopCarrier().dial()
}
