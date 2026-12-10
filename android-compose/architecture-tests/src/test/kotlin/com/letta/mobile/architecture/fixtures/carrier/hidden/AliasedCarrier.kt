package com.letta.mobile.architecture.fixtures.carrier.hidden

import com.letta.mobile.architecture.fixtures.carrier.spi.NodeCarrier as Carrier

/** Implements the SPI under an import alias, so the name it writes is not the SPI's. */
class AliasedCarrier : Carrier {
    override fun dial(): String = "aliased"
}
