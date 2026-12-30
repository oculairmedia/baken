package ca.oculair.baken.data.voice.host.v2

import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import ca.oculair.baken.data.voice.host.v2.base.VoiceSettingsRevision
import ca.oculair.baken.data.voice.host.v2.base.WireEnumSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** This device's standing for voice, as the host sees it. The host keys it by the paired peer. */
@Serializable(with = DeviceStandingSerializer::class)
internal enum class DeviceStanding(
    /** The wire string. */
    val wire: String,
) {
    /** This device may start turns and calls. */
    ACTIVE("active"),

    /** Another device is active; stay silent. */
    STANDBY("standby"),

    /** No device is active. */
    NONE("none"),

    /** A value this client does not know; treat as [STANDBY]. */
    UNKNOWN("unknown"),
}

/** Serializer for [DeviceStanding]. */
internal object DeviceStandingSerializer :
    WireEnumSerializer<DeviceStanding>("DeviceStanding", DeviceStanding.entries, { it.wire }, DeviceStanding.UNKNOWN)

/** Why a device's standing changed. */
@Serializable(with = DeviceChangeReasonSerializer::class)
internal enum class DeviceChangeReason(
    /** The wire string. */
    val wire: String,
) {
    /** This device selected itself. */
    SELECTED("selected"),

    /** Another device took over. */
    TAKEN_OVER("taken_over"),

    /** The active device's connection dropped and the grace ended. */
    DISCONNECTED("disconnected"),

    /** The active device released. */
    RELEASED("released"),

    /** A running turn or call was fenced by a takeover. */
    FENCED("fenced"),

    /** A value this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [DeviceChangeReason]. */
internal object DeviceChangeReasonSerializer :
    WireEnumSerializer<DeviceChangeReason>("DeviceChangeReason", DeviceChangeReason.entries, { it.wire }, DeviceChangeReason.UNKNOWN)

/** `voice.v2.device.state` result and the body of the pushed [DeviceFrame]. */
@Serializable
internal data class DeviceState(
    /** This device's standing. */
    @SerialName("state") val state: DeviceStanding,
    /** The settings version, so a client knows when to re-read them. */
    @SerialName("settings_revision") val settingsRevision: VoiceSettingsRevision? = null,
)

/** `voice.v2.device.select` params. */
@Serializable
internal data class DeviceSelectRequest(
    /** True to take over from another active device; false fails with `voice.v2.standby`. The alpha sends true. */
    @SerialName("takeover") val takeover: Boolean = false,
)

/** The `voice_v2_device` frame the host pushes on the control channel when this device's standing changes. */
@Serializable
internal data class DeviceFrame(
    /** The frame type, `voice_v2_device`. */
    @SerialName("type") val type: String = HostVoiceV2Wire.DEVICE_FRAME_TYPE,
    /** The new standing. */
    @SerialName("state") val state: DeviceStanding,
    /** Why it changed; never names the other device. */
    @SerialName("reason") val reason: DeviceChangeReason? = null,
    /** The settings version. */
    @SerialName("settings_revision") val settingsRevision: VoiceSettingsRevision? = null,
)
