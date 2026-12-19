package ca.oculair.baken.data.controller.node.iroh.voice.v2.device

import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.controller.node.iroh.hostWireJson
import ca.oculair.baken.data.voice.host.v2.DeviceFrame
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Pushes each [DeviceTransition] to its device as a `voice_v2_device` frame on the peer's control channel, through [push]
 * (the endpoint's `pushToPeer`). The write runs on [scope], so the registry never waits on a slow peer; a peer with no live
 * connection misses the frame and reads its standing with `voice.v2.device.state` when it next connects. The frame carries
 * the standing and the reason only and never names the other device.
 */
internal class PushedDeviceEvents(
    private val scope: CoroutineScope,
    private val push: suspend (endpointId: TransportPeerId, frame: String) -> Boolean,
) : DeviceEventSink {
    override fun deliver(transition: DeviceTransition) {
        val frame = frame(transition)
        scope.launch {
            val delivered = runCatching { push(TransportPeerId(transition.peer), frame) }.getOrDefault(false)
            Telemetry.event(
                "VoiceHost", "device_event.pushed",
                "standing" attr transition.standing.wire,
                "delivered" attr delivered.toString(),
            )
        }
    }

    internal companion object {
        /** The frame text for [transition]. */
        fun frame(transition: DeviceTransition): String =
            hostWireJson(DeviceFrame.serializer(), DeviceFrame(state = transition.standing, reason = transition.reason)).toString()
    }
}
