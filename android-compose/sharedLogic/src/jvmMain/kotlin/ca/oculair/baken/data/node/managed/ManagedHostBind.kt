package ca.oculair.baken.data.node.managed

/** Explicit IPv4 bind for the test host. Neither transport enables relays. */
public class ManagedHostBind(address: String, shellPort: Int, corePort: Int) {
    init {
        val parts = address.split('.')
        require(parts.size == 4 && parts.all { part ->
            part.toIntOrNull()?.let { it in 0..255 && it.toString() == part } == true
        }) { "Managed host bind must be a numeric IPv4 address" }
        require(shellPort in 1..65535 && corePort in 1..65535 && shellPort != corePort) {
            "Managed host requires two distinct fixed UDP ports"
        }
    }

    internal val shell = "$address:$shellPort"
    internal val core = "$address:$corePort"
}

public fun managedDefaultBind(relay: Boolean): String = if (relay) "0.0.0.0:0" else "127.0.0.1:0"
