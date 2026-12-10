package com.letta.mobile.architecture.fixtures.carrier.derived

import com.letta.mobile.architecture.fixtures.carrier.spi.DerivedCarrier

class DerivedShell {
    fun attach(): String = DerivedCarrier().dial()
}
