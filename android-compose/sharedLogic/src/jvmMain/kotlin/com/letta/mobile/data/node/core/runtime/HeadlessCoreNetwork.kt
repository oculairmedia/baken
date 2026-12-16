package com.letta.mobile.data.node.core.runtime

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
