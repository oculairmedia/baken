package ca.oculair.baken.data.node.carrier

/** Authenticated, dedicated join session; a null frame denotes clean stream EOF. */
internal interface DeviceJoinChannel {
    val peer: String
    fun selectedPath(): String? = null
    val protocol: String
    suspend fun readFrame(limit: Int): String?
    suspend fun writeFrame(text: String, limit: Int)
    suspend fun finish()
    suspend fun awaitClosed()
    fun close()
}

internal class DeviceJoinWireFailure(val oversized: Boolean = false, val malformed: Boolean = false) : Exception()
