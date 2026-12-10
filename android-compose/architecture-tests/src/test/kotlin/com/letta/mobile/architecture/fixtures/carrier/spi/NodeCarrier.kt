package com.letta.mobile.architecture.fixtures.carrier.spi

interface NodeCarrier {
    fun dial(): String
}

class LoopCarrier : NodeCarrier {
    override fun dial(): String = "loop"
}
