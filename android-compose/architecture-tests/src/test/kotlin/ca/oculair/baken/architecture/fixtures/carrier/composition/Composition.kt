package ca.oculair.baken.architecture.fixtures.carrier.composition

import ca.oculair.baken.architecture.fixtures.carrier.spi.LoopCarrier
import ca.oculair.baken.architecture.fixtures.carrier.spi.NodeCarrier

object Composition {
    fun carrier(): NodeCarrier = LoopCarrier()
}
