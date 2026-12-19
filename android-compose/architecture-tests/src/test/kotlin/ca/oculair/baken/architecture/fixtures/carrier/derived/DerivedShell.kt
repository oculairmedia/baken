package ca.oculair.baken.architecture.fixtures.carrier.derived

import ca.oculair.baken.architecture.fixtures.carrier.spi.DerivedCarrier

class DerivedShell {
    fun attach(): String = DerivedCarrier().dial()
}
