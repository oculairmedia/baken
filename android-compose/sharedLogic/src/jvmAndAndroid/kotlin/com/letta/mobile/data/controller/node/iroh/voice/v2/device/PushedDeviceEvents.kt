package com.letta.mobile.data.controller.node.iroh.voice.v2.device

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.DeviceFrame
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pushes each [DeviceTransition] to its device as a `voice_v2_device` frame on the peer's stream channel,
 * through [push] (the endpoint's `pushToPeer`). The write runs on [scope], so the registry never waits on a
 * slow peer; a peer with no live connection simply misses the event and reads its state with
 * `voice.v2.device.state` when it next connects. The frame carries the standing and the reason only; the epoch stays on the host.
 */
internal class PushedDeviceEvents(
    private val scope: CoroutineScope,
    private val push: suspend (endpointId: String, frame: String) -> Boolean,
) : DeviceEventSink {
    override fun deliver(transition: DeviceTransition) {
        val frame = frame(transition)
        scope.launch {
            val delivered = runCatching { push(transition.peer.value, frame) }.getOrDefault(false)
            Telemetry.event(
                "VoiceHost", "device_event.pushed",
                "standing" attr transition.standing.wire,
                "delivered" attr delivered.toString(),
            )
        }
    }

    internal companion object {
        /** The frame text for [transition]. */
        fun frame(transition: DeviceTransition): String {
            val frame = DeviceFrame(state = transition.standing, reason = transition.reason)
            val body = LettaJson.wire.encodeToJsonElement(DeviceFrame.serializer(), frame) as JsonObject
            return buildJsonObject {
                put("type", HostVoiceV2Wire.DEVICE_FRAME_TYPE)
                body.forEach { (key, value) -> if (key != "type") put(key, value) }
            }.toString()
        }
    }
}
