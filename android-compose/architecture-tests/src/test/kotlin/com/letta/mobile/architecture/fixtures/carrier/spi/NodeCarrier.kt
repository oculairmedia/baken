package com.letta.mobile.architecture.fixtures.carrier.spi

interface NodeCarrier {
    fun dial(): String
}

class LoopCarrier : NodeCarrier {
    override fun dial(): String = "loop"
}

open class BaseCarrier : NodeCarrier {
    override fun dial(): String = "base"
}

/** Implements the SPI only through [BaseCarrier], so its own constant pool never names the SPI. */
class DerivedCarrier : BaseCarrier()
