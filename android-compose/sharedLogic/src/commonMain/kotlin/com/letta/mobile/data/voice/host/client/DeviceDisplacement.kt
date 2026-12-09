package com.letta.mobile.data.voice.host.client

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.DeviceFrame
import com.letta.mobile.data.voice.host.v2.DeviceStanding
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonObject

/**
 * Emits once each time the host tells this device it is no longer the active voice device (another device took the selection
 * over). The host's `voice_v2_device` frames are read here, at the boundary, and nothing of the other device is in them. A frame
 * that is not for the device's standing, or that cannot be read, is ignored; an unknown standing counts as standby, as the
 * contract says.
 */
fun HostVoiceLink.displacements(): Flow<Unit> = devicePushes.mapNotNull { push -> if (push.isDisplacement()) Unit else null }

private fun JsonObject.isDisplacement(): Boolean {
    val frame = runCatching { LettaJson.wire.decodeFromJsonElement(DeviceFrame.serializer(), this) }.getOrNull() ?: return false
    return frame.type == HostVoiceV2Wire.DEVICE_FRAME_TYPE &&
        (frame.state == DeviceStanding.STANDBY || frame.state == DeviceStanding.UNKNOWN)
}
