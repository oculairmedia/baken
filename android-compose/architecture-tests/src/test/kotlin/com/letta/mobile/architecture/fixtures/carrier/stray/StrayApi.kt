package com.letta.mobile.architecture.fixtures.carrier.stray

import com.letta.mobile.architecture.fixtures.carrier.spi.NodeCarrier

/** A shell's own carrier interface: a class that implements only this still implements the SPI. */
interface StrayApi : NodeCarrier

class StrayApiCarrier : StrayApi {
    override fun dial(): String = "stray api"
}
