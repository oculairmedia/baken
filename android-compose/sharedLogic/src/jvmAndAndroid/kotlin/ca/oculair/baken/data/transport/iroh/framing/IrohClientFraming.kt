package ca.oculair.baken.data.transport.iroh.framing

/** Readers may decode coalesced frames and pushes before the control consumer observes the auth response. */
internal class IrohClientFraming(private val gzipCapability: String) {
    @Volatile var receiveGzip = false
        private set
    @Volatile var capabilities: Set<String> = emptySet()
        private set

    val canSend: Boolean get() = receiveGzip && gzipCapability in capabilities

    fun offer(local: List<String>?) {
        capabilities = emptySet()
        receiveGzip = gzipCapability in local.orEmpty()
    }

    fun accept(remote: List<String>?) {
        capabilities = remote.orEmpty().toSet()
    }
}
