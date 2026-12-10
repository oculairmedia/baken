package com.letta.mobile.architecture.fixtures.carrier.shell

import com.letta.mobile.architecture.fixtures.carrier.spi.NodeCarrier

class Shell(private val carrier: NodeCarrier) {
    fun attach(): String = carrier.dial()
}
