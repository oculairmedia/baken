package com.letta.mobile.data.voice.host.v2

/**
 * Names, capability and limits of the voice-endpoint v2 family, shared by host and client.
 *
 * v2 sits beside `voice_endpoint_v1` ([com.letta.mobile.data.voice.host.HostVoiceWire]): a host serves
 * both, and a client picks the highest family both advertise (see `voice-endpoint-v1.md`, "v2
 * coexistence"). Every method is an `admin_rpc` method; fields are snake_case, readers ignore unknown
 * fields, writers omit null optional fields.
 *
 * NOTE (reconciliation): these types were written ahead of `voice-endpoint-v2.md`
 * (branch `letta/voice-host-contract-jmi80`). Names that differ there win; this file is the single
 * place to change.
 */
object HostVoiceV2Wire {
    /** The contract version every v2 status and write carries. */
    const val CONTRACT_VERSION: Int = 2

    /** Advertised by a host that serves every v2 method. */
    const val CAPABILITY: String = "voice_endpoint_v2"

    /** Reads the host-owned voice settings (primary agent, phrase assignments). */
    const val SETTINGS_GET: String = "voice.v2.settings.get"

    /** Writes the host-owned voice settings. */
    const val SETTINGS_SET: String = "voice.v2.settings.set"

    /** Reads the wake catalog the host serves. */
    const val WAKE_CATALOG: String = "voice.v2.wake.catalog"

    /** Reads one chunk of one catalogued wake asset. */
    const val WAKE_ASSET: String = "voice.v2.wake.asset"

    /** Makes the calling device the active voice device (explicit takeover). */
    const val DEVICE_SELECT: String = "voice.v2.device.select"

    /** Says the calling device stops being the active voice device. */
    const val DEVICE_RELEASE: String = "voice.v2.device.release"

    /** Reads whether the calling device is the active voice device. */
    const val DEVICE_STATUS: String = "voice.v2.device.status"

    /** Submits one utterance (text, or a clip for server triage) as a turn in the bound agent's conversation. */
    const val TURN_SUBMIT: String = "voice.v2.turn.submit"

    /** Every v2 control method. */
    val METHODS: Set<String> = setOf(
        SETTINGS_GET, SETTINGS_SET, WAKE_CATALOG, WAKE_ASSET, DEVICE_SELECT, DEVICE_RELEASE, DEVICE_STATUS, TURN_SUBMIT,
    )

    /** Frame type of a pushed active-device event. */
    const val DEVICE_EVENT_FRAME_TYPE: String = "voice_device_event"

    /** Most bytes of one wake asset chunk, before base64. */
    const val MAX_ASSET_CHUNK_BYTES: Int = 262_144

    /** Longest utterance text accepted, in characters. */
    const val MAX_UTTERANCE_CHARS: Int = 4_096

    /** Most phrase assignments one settings write may carry. */
    const val MAX_ASSIGNMENTS: Int = 64

    /** Sample rate of live call audio on the relay, in Hz: positions on the live wire count samples at this rate. */
    const val LIVE_SAMPLE_RATE_HZ: Int = 24_000
}
