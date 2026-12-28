package ca.oculair.baken.data.node

import ca.oculair.baken.data.node.carrier.iroh.IrohDeviceProtocols
import ca.oculair.baken.data.node.carrier.iroh.withIrohDeviceProtocols
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.joinwriter.turn.JoinedDial
import ca.oculair.baken.data.node.joinwriter.turn.HolderExecutor
import ca.oculair.baken.data.node.joinwriter.turn.JoinedProtocols
import ca.oculair.baken.data.node.joinwriter.turn.runJoinedHolder

internal fun joinedIrohDial(
    device: JoiningDevice, ticket: String, shell: String, executor: HolderExecutor, active: () -> Boolean,
): JoinedDial =
    object : JoinedDial {
        override suspend fun connect(protocol: String, exchange: suspend (DeviceJoinChannel) -> String): String =
            connectWithHolder(protocol) { wire, _ -> exchange(wire) }

        override suspend fun connectWithHolder(
            protocol: String, exchange: suspend (DeviceJoinChannel, (suspend () -> Unit)?) -> String,
        ): String {
            val key = device.shellKey()
            try {
                return withIrohDeviceProtocols(key, ticket) { endpoint ->
                    val protocols = JoinedProtocols<IrohDeviceProtocols, DeviceJoinChannel>(
                        join = { bound, alpn, use -> bound.join(alpn, use) },
                        holder = { bound -> runJoinedHolder(shell, executor, active) { bound.holder(it) } },
                    )
                    protocols.connect(protocol, { use -> use(endpoint) }, exchange)
                }
            } finally {
                key.fill(0)
            }
        }
    }
