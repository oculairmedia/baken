package ca.oculair.baken.architecture.fixtures.carrier.stray

import ca.oculair.baken.architecture.fixtures.carrier.spi.NodeCarrier

fun anonymousCarrier(): NodeCarrier = object : NodeCarrier {
    override fun dial(): String = "anonymous"
}
