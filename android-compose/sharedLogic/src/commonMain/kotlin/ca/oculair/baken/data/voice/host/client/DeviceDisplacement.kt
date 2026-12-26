package ca.oculair.baken.data.voice.host.client

import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.voice.host.v2.DeviceFrame
import ca.oculair.baken.data.voice.host.v2.DeviceState
import ca.oculair.baken.data.voice.host.v2.DeviceStanding
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonObject

/**
 * Emits once each time the host tells this device it is no longer the active voice device (another device took the selection
 * over). The host's `voice_v2_device` frames are read here, at the boundary, and nothing of the other device is in them. A frame
 * that is not for the device's standing, or that cannot be read, is ignored; an unknown standing counts as standby, as the
 * contract says.
 */
fun HostVoiceLink.displacements(): Flow<Unit> = devicePushes.mapNotNull { push -> if (push.isDisplacement()) Unit else null }

/**
 * [displacements], each confirmed against the host's current standing for this device before it is passed on. The host's push is
 * asynchronous, so one can arrive after this device took the selection back (a restarted session); reading `voice.v2.device.state`
 * says whether the loss still stands. A device that is still active, or whose standing cannot be read, is not displaced: a missed
 * loss is caught by the host's refusal of the device's next turn, which ends the session the same way.
 *
 * Each confirmation carries the value [stamp] had just before the standing was read. The read takes time, and a new session can
 * start and select the device while it is in flight; the caller compares the stamp with its current one and ignores a
 * confirmation that is older than the session it would end.
 */
internal fun HostVoiceLink.confirmedDisplacements(stamp: () -> Long): Flow<Long> =
    displacements().map { stamp() }.filter { !stillActive() }

private suspend fun HostVoiceLink.stillActive(): Boolean {
    val reply = try {
        call(HostVoiceV2Wire.DEVICE_STATE, JsonObject(emptyMap()))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return true
    }
    val state = reply.result?.takeIf { reply.success }?.let {
        runCatching { LettaJson.wire.decodeFromJsonElement(DeviceState.serializer(), it) }.getOrNull()
    }
    return state == null || state.state == DeviceStanding.ACTIVE
}

private fun JsonObject.isDisplacement(): Boolean {
    val frame = runCatching { LettaJson.wire.decodeFromJsonElement(DeviceFrame.serializer(), this) }.getOrNull() ?: return false
    return frame.type == HostVoiceV2Wire.DEVICE_FRAME_TYPE &&
        (frame.state == DeviceStanding.STANDBY || frame.state == DeviceStanding.UNKNOWN)
}
