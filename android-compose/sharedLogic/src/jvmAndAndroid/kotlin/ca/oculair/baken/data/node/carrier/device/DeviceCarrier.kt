package ca.oculair.baken.data.node.carrier.device

import ca.oculair.baken.data.node.carrier.DeviceJoinChannel

internal class DeviceDial(val key: ByteArray, val ticket: String)
@JvmInline
internal value class DeviceProtocol(val value: String)

internal interface DeviceProtocols {
    suspend fun join(protocol: DeviceProtocol, use: suspend (DeviceJoinChannel) -> String): String
    suspend fun holder(serve: suspend (HolderLink) -> Unit)
}

internal interface DeviceCarrier<H> {
    suspend fun dial(address: DeviceDial, use: suspend (DeviceProtocols) -> String): String
    fun joinHandler(protocol: DeviceProtocol, opensStream: Boolean, authorized: (String) -> Boolean,
        exchange: suspend (DeviceJoinChannel) -> String): H
    fun holderHandler(authorized: (String) -> Boolean, serve: suspend (HolderLink) -> Unit): H
}
