package ca.oculair.baken.data.node.core.runtime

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
    internal var joinedLoopback = false
        private set

    internal var joined: JoinedPins? = null
        private set

    internal constructor(key: File, bind: String, receipt: File, pins: JoinedPins, loopback: Boolean) :
        this(key, bind, loopback, receipt) {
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

internal class JoinedPins(
    val self: String,
    val host: String,
    val current: () -> Boolean,
    val key: () -> ByteArray,
) {
    init {
        val id = Regex("[a-f0-9]{64}")
        require(self != host && id.matches(self) && id.matches(host))
    }

    fun verify(local: String, peer: String) {
        check(current() && self == local && host == peer)
    }
}
