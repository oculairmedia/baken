package ca.oculair.baken.architecture.fixtures.carrier.hidden

import ca.oculair.baken.architecture.fixtures.carrier.spi.NodeCarrier

/** Names the SPI in backticks. */
class BacktickCarrier : `NodeCarrier` {
    override fun dial(): String = "backtick"
}
