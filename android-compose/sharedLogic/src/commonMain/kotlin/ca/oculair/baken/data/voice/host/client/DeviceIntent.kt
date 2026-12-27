package ca.oculair.baken.data.voice.host.client

import ca.oculair.baken.data.voice.activation.VoiceActivationKind

/**
 * What a voice request may do about the host's one active voice device (`voice.v2.device.select`).
 *
 * The split is about who started the request. A person who explicitly starts voice mode on this device (the voice button,
 * Retry on a refusal, the call button) has chosen THIS device, so the start takes the selection over from another
 * device ([TAKE_OVER]); the displaced device is told by the host and stops its own voice mode. Anything that runs without
 * that choice (the wake phrase, resuming a loop after a call, a call the host's triage escalated to) must never steal it.
 */
enum class DeviceIntent {
    /** Never select: the request goes as the standing device, and a standby device is refused (`DEVICE_NOT_SELECTED`). */
    NONE,

    /** Select this device when no device is active, never displace the active one. */
    CLAIM,

    /** An explicit start on this device: select it, displacing the active device (`takeover=true`). */
    TAKE_OVER,
}

/**
 * What a start by this activation may do about the host's active voice device. A person's start (the button, a key,
 * push-to-talk) is the choice of this device and takes it over; the wake phrase is background standby and never steals it.
 */
internal fun VoiceActivationKind.deviceIntent(): DeviceIntent =
    if (this == VoiceActivationKind.WAKE_WORD) DeviceIntent.NONE else DeviceIntent.TAKE_OVER
