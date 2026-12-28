package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.core.device.DeviceJoinDesktop
import ca.oculair.baken.data.node.devicejoin.DEVICE_JOIN
import ca.oculair.baken.data.node.devicejoin.DEVICE_RESUME
import ca.oculair.baken.data.node.devicejoin.connectDeviceJoin
import ca.oculair.baken.data.node.devicejoin.retryPendingDeviceResume

internal fun interface JoinedDial {
    suspend fun connect(protocol: String, exchange: suspend (DeviceJoinChannel) -> String): String
}

internal class JoinedConnection(
    private val device: DeviceJoinDesktop,
    private val shell: String,
    private val dial: JoinedDial,
    private val firstProtocol: () -> String,
) {
    suspend fun run(prepare: suspend () -> Unit, onActive: () -> Unit, onClose: () -> Unit): String = retryPendingDeviceResume { active ->
        val protocol = firstProtocol()
        check(protocol == DEVICE_JOIN || protocol == DEVICE_RESUME)
        dial.connect(protocol) { wire ->
            connectDeviceJoin(wire, shell, device, onActive = {
                onActive()
                active()
            }, onClose = onClose, prepare = prepare)
        }
    }
}
