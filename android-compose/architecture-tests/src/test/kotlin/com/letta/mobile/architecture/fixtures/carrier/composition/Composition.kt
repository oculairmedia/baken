package com.letta.mobile.architecture.fixtures.carrier.composition

import com.letta.mobile.architecture.fixtures.carrier.spi.LoopCarrier
import com.letta.mobile.architecture.fixtures.carrier.spi.NodeCarrier

object Composition {
    fun carrier(): NodeCarrier = LoopCarrier()
}
