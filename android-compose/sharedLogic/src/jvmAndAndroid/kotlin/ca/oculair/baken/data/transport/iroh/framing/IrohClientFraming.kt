package ca.oculair.baken.data.transport.iroh.framing

import ca.oculair.baken.data.transport.iroh.IrohFrameCodec

/** Readers may decode coalesced frames and pushes before the control consumer observes the auth response. */
internal class IrohClientFraming {
    @Volatile private var receiveGzip = false
    @Volatile var capabilities: Set<String> = emptySet()
        private set

    val canSend: Boolean get() = receiveGzip && IrohFrameCodec.GZIP_CAPABILITY in capabilities

    fun offer(local: List<String>?) {
        capabilities = emptySet()
        receiveGzip = IrohFrameCodec.GZIP_CAPABILITY in local.orEmpty()
    }

    fun accept(remote: List<String>?) {
        capabilities = remote.orEmpty().toSet()
    }

    fun decoder() = IrohFrameCodec.Decoder().apply { gzipAllowed = { receiveGzip } }
}
