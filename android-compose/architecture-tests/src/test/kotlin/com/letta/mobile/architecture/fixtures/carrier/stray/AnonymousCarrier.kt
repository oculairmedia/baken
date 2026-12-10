package com.letta.mobile.architecture.fixtures.carrier.stray

import com.letta.mobile.architecture.fixtures.carrier.spi.NodeCarrier

fun anonymousCarrier(): NodeCarrier = object : NodeCarrier {
    override fun dial(): String = "anonymous"
}
