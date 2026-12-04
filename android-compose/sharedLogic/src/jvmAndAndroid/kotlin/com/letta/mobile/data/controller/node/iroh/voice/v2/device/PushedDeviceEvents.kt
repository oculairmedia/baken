package com.letta.mobile.data.controller.node.iroh.voice.v2.device

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.HostVoiceDeviceEvent
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.VoiceDeviceEventKind
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pushes each [DeviceTransition] to its device as a `voice_device_event` frame on the peer's stream channel,
 * through [push] (the endpoint's `pushToPeer`). The write runs on [scope], so the registry never waits on a
 * slow peer; a peer with no live connection simply misses the event and reads its state with
 * `voice.v2.device.status` when it next connects. The frame carries the event kind and epoch only.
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
                "kind" attr transition.kind.name,
                "delivered" attr delivered.toString(),
            )
        }
    }

    internal companion object {
        /** The frame text for [transition]. */
        fun frame(transition: DeviceTransition): String {
            val event = HostVoiceDeviceEvent(
                event = if (transition.kind == VoiceDeviceEventKind.SELECTED) VoiceDeviceEventKind.WIRE_SELECTED else VoiceDeviceEventKind.WIRE_STANDBY,
                epoch = transition.epoch,
            )
            val body = LettaJson.persisted.encodeToJsonElement(HostVoiceDeviceEvent.serializer(), event) as JsonObject
            return buildJsonObject {
                put("type", HostVoiceV2Wire.DEVICE_EVENT_FRAME_TYPE)
                body.forEach { (key, value) -> put(key, value) }
            }.toString()
        }
    }
}
