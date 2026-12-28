package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import ca.oculair.baken.data.node.core.device.DeviceJoinDesktop
import ca.oculair.baken.data.node.devicejoin.DEVICE_JOIN
import ca.oculair.baken.data.node.devicejoin.DEVICE_RESUME
import ca.oculair.baken.data.node.devicejoin.connectDeviceJoin
import ca.oculair.baken.data.node.devicejoin.retryPendingDeviceResume

internal fun interface JoinedDial {
    suspend fun connect(protocol: String, exchange: suspend (DeviceJoinChannel) -> String): String

    suspend fun connectWithHolder(
        protocol: String, exchange: suspend (DeviceJoinChannel, (suspend () -> Unit)?) -> String,
    ): String = connect(protocol) { exchange(it, null) }
}

internal class JoinedConnection(
    private val device: DeviceJoinDesktop,
    private val shell: String,
    private val dial: JoinedDial,
    private val nextProtocol: () -> String,
    private val beforeRedeem: () -> Unit,
) {
    suspend fun run(prepare: suspend () -> Unit, onActive: () -> Unit, onClose: () -> Unit): String = retryPendingDeviceResume { active ->
        val protocol = nextProtocol()
        check(protocol == DEVICE_JOIN || protocol == DEVICE_RESUME)
        dial.connectWithHolder(protocol) { wire, openHolder ->
            coroutineScope {
                var holder: kotlinx.coroutines.Job? = null
                try {
                    connectDeviceJoin(wire, shell, device, onActive = {
                        onActive()
                        active()
                        openHolder?.let { open -> holder = launch { open() } }
                    }, onClose = {
                        holder?.cancel()
                        onClose()
                    }, prepare = prepare, beforeRedeem = beforeRedeem)
                } finally {
                    holder?.cancel()
                }
            }
        }
    }
}
