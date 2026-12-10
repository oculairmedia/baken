package com.letta.mobile.architecture.fixtures.carrier.stray

import com.letta.mobile.architecture.fixtures.carrier.spi.NodeCarrier

class StrayCarrier : NodeCarrier {
    override fun dial(): String = "stray"
}
