package com.letta.mobile.architecture.fixtures.carrier.leak

import com.letta.mobile.architecture.fixtures.carrier.spi.LoopCarrier

class LeakyShell {
    fun attach(): String = LoopCarrier().dial()
}
