package com.letta.mobile.data.chat.exchanges

import kotlinx.serialization.json.Json

/** Decodes only frozen v1 exchange records and safely ignores additive contract fields. */
object AgentExchangeWireCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun decodeOrNull(raw: String): AgentExchangeWire? =
        runCatching { json.decodeFromString(AgentExchangeWire.serializer(), raw) }.getOrNull()
}
