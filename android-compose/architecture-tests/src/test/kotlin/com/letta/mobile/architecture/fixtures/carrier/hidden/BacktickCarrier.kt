package com.letta.mobile.architecture.fixtures.carrier.hidden

import com.letta.mobile.architecture.fixtures.carrier.spi.NodeCarrier

/** Names the SPI in backticks. */
class BacktickCarrier : `NodeCarrier` {
    override fun dial(): String = "backtick"
}
