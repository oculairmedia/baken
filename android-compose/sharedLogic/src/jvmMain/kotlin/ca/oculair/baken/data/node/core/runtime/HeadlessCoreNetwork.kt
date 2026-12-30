package ca.oculair.baken.data.node.core.runtime

import ca.oculair.baken.data.node.core.device.JoinedReceipt
import java.io.File

/**
 * Explicit network opt-in. [endpointKey] names the persisted Kotlin endpoint seed. [membership]
 * can supply a shared genesis id followed by one signed envelope per line, all hex. The core
 * verifies the envelopes and activation requires active membership before publishing an address.
 */
class HeadlessCoreNetwork(
    internal val endpointKey: File,
    internal val bind: String,
    internal val directOnly: Boolean,
    internal val membership: File? = null,
) {
    internal fun allowsScratch(bootstrap: File): Boolean =
        membership == bootstrap && (directOnly || joined != null || managedBind != null)

    internal fun hostBindAddress(): String = if (joinedLoopback) "127.0.0.1:0" else managedBind ?: bind

    internal var managedBind: String? = null
        private set

    internal constructor(key: File, membership: File, managedBind: String, relay: Boolean = false) :
        this(key, "0.0.0.0:0", !relay, membership) {
        this.managedBind = managedBind
    }

    internal var joinedLoopback = false
        private set

    internal var joined: JoinedPins? = null
        private set

    internal constructor(key: File, bind: String, pins: JoinedPins, loopback: Boolean) :
        this(key, bind, loopback, pins.bootstrap) {
        joined = pins
        joinedLoopback = loopback
    }

    init {
        val port = bind.substringAfterLast(':').toIntOrNull()
        require(port != null && port in 0..MAX_PORT && bind == "0.0.0.0:$port") {
            "--core-iroh-bind requires 0.0.0.0:<UDP port> (0 for an ephemeral port)"
        }
    }

    private companion object {
        const val MAX_PORT = 65535
    }
}

internal class JoinedPins(receipt: JoinedReceipt) {
    val self = receipt.self
    val host = receipt.host
    val bootstrap = receipt.bootstrap
    val current = receipt.current
    val key = receipt::key

    init {
        val id = Regex("[a-f0-9]{64}")
        require(self != host && id.matches(self) && id.matches(host))
    }

    fun verify(local: String, peer: String) {
        check(current() && self == local && host == peer)
    }
}
