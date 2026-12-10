package com.letta.mobile.architecture.fixtures.carrier.hidden

/** Implements the SPI only through [CarrierType], declared in another file. */
class TypeAliasedCarrier : CarrierType {
    override fun dial(): String = "type alias"
}
