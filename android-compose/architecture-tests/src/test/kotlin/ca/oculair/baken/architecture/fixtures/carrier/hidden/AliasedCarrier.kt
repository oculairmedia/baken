package ca.oculair.baken.architecture.fixtures.carrier.hidden

import ca.oculair.baken.architecture.fixtures.carrier.spi.NodeCarrier as Carrier

/** Implements the SPI under an import alias, so the name it writes is not the SPI's. */
class AliasedCarrier : Carrier {
    override fun dial(): String = "aliased"
}
