package ca.oculair.baken.architecture.fixtures.carrier.stray

import ca.oculair.baken.architecture.fixtures.carrier.spi.NodeCarrier

class StrayCarrier : NodeCarrier {
    override fun dial(): String = "stray"
}
