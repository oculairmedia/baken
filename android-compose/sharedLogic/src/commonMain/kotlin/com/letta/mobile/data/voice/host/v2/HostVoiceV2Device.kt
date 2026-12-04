package com.letta.mobile.data.voice.host.v2

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Where the calling device stands among the host's paired devices. Derived from [HostVoiceDeviceStatus.state],
 * a raw wire string read at the boundary: a value this build does not know is [UNKNOWN], never a failure.
 */
enum class VoiceDeviceState {
    /** The calling device is the active voice device; its wake turns are served. */
    ACTIVE,

    /** Another device is active; the calling device stays silent. */
    STANDBY,

    /** No device is active. */
    NONE,

    /** A state this build does not know. */
    UNKNOWN,
    ;

    /** The wire strings and their reading. */
    companion object {
        /** Wire string of [ACTIVE]. */
        const val WIRE_ACTIVE: String = "active"

        /** Wire string of [STANDBY]. */
        const val WIRE_STANDBY: String = "standby"

        /** Wire string of [NONE]. */
        const val WIRE_NONE: String = "none"

        /** The state [wire] names, or [UNKNOWN]. */
        fun fromWire(wire: String?): VoiceDeviceState = when (wire) {
            WIRE_ACTIVE -> ACTIVE
            WIRE_STANDBY -> STANDBY
            WIRE_NONE -> NONE
            else -> UNKNOWN
        }

        /** The wire string of [state]; [UNKNOWN] is never written. */
        fun toWire(state: VoiceDeviceState): String = when (state) {
            ACTIVE -> WIRE_ACTIVE
            STANDBY -> WIRE_STANDBY
            NONE, UNKNOWN -> WIRE_NONE
        }
    }
}

/** What `voice.v2.device.select`, `.release` and `.status` answer. */
@Serializable
data class HostVoiceDeviceStatus(
    /** The contract version the host answered with. */
    @SerialName("contract_version") val contractVersion: Int = HostVoiceV2Wire.CONTRACT_VERSION,
    /** Raw wire state: `active`, `standby` or `none`; read through [deviceState]. */
    @SerialName("state") val state: String,
    /** The fencing epoch of the active device, set only while the calling device is active. */
    @SerialName("epoch") val epoch: Long? = null,
) {
    /** The state, with an unknown wire value read as [VoiceDeviceState.UNKNOWN]. */
    val deviceState: VoiceDeviceState get() = VoiceDeviceState.fromWire(state)
}

/** Pushed to a device, in a `voice_device_event` frame, when its place among the devices changes. */
@Serializable
data class HostVoiceDeviceEvent(
    /** Raw wire kind: `selected` (this device became active) or `standby` (another device took over); read through [eventKind]. */
    @SerialName("event") val event: String,
    /** The epoch the event belongs to. */
    @SerialName("epoch") val epoch: Long,
) {
    /** The kind, with an unknown wire value read as [VoiceDeviceEventKind.UNKNOWN]. */
    val eventKind: VoiceDeviceEventKind get() = VoiceDeviceEventKind.fromWire(event)
}

/** What changed for a device. */
enum class VoiceDeviceEventKind {
    /** The device became the active voice device. */
    SELECTED,

    /** Another device took over; this device is on standby. */
    STANDBY,

    /** A kind this build does not know. */
    UNKNOWN,
    ;

    /** The wire strings and their reading. */
    companion object {
        /** Wire string of [SELECTED]. */
        const val WIRE_SELECTED: String = "selected"

        /** Wire string of [STANDBY]. */
        const val WIRE_STANDBY: String = "standby"

        /** The kind [wire] names, or [UNKNOWN]. */
        fun fromWire(wire: String?): VoiceDeviceEventKind = when (wire) {
            WIRE_SELECTED -> SELECTED
            WIRE_STANDBY -> STANDBY
            else -> UNKNOWN
        }
    }
}
