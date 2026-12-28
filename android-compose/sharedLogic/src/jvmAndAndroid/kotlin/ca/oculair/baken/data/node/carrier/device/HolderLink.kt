package ca.oculair.baken.data.node.carrier.device

import ca.oculair.baken.data.node.carrier.DeviceJoinChannel

internal const val HOLDER_TURNS = "baken/holder-turns/1"


internal interface HolderLink {
    val peer: String
    fun selectedPath(): String? = null
    suspend fun <T> turn(exchange: suspend (DeviceJoinChannel) -> T): T
    suspend fun awaitClosed()
    fun close()
}
