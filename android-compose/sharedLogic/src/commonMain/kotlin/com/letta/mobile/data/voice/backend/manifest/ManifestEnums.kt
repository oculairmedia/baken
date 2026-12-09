package com.letta.mobile.data.voice.backend.manifest

import com.letta.mobile.data.voice.host.v2.base.WireEnumSerializer
import kotlinx.serialization.Serializable

/** Audio codec of a plugin stream. Positions and lengths always count decoded samples, whichever codec carries them. */
@Serializable(with = AudioCodecSerializer::class)
internal enum class AudioCodec(val wire: String) {
    /** Signed 16-bit little-endian PCM, interleaved. */
    PCM16("pcm16"),

    /** An Ogg Opus stream; a reply item's chunks are one continuous stream. */
    OPUS_OGG("opus_ogg"),

    /** A codec this reader does not know. */
    UNKNOWN("unknown"),
}

internal object AudioCodecSerializer :
    WireEnumSerializer<AudioCodec>("AudioCodec", AudioCodec.entries, { it.wire }, AudioCodec.UNKNOWN)

/** How audio chunks travel: inside the JSON event, or as the binary frame that follows its header. */
@Serializable(with = AudioTransportSerializer::class)
internal enum class AudioTransport(val wire: String) {
    /** The event carries `audio`, base64. */
    BASE64("base64"),

    /** The event carries `bytes`; the next WebSocket frame is that many raw bytes. */
    BINARY("binary"),

    /** A placement this reader does not know. */
    UNKNOWN("unknown"),
}

internal object AudioTransportSerializer :
    WireEnumSerializer<AudioTransport>("AudioTransport", AudioTransport.entries, { it.wire }, AudioTransport.UNKNOWN)

/** Whether the backend listens while it speaks. */
@Serializable(with = ManifestModeSerializer::class)
internal enum class ManifestMode(val wire: String) {
    /** Listens and speaks at once. */
    FULL_DUPLEX("full_duplex"),

    /** Alternates: a reply starts after a user turn ends. */
    TURN_BASED("turn_based"),

    /** A mode this reader does not know; the host refuses the plugin. */
    UNKNOWN("unknown"),
}

internal object ManifestModeSerializer :
    WireEnumSerializer<ManifestMode>("ManifestMode", ManifestMode.entries, { it.wire }, ManifestMode.UNKNOWN)

/** Who decides that a user turn ended. */
@Serializable(with = TurnTakingSerializer::class)
internal enum class TurnTaking(val wire: String) {
    /** The plugin decides and sends `user.turn.*`. */
    NATIVE("native"),

    /** The host runs voice activity detection and sends `input.commit`. */
    HOST_VAD("host_vad"),

    /** A value this reader does not know; the host refuses the plugin. */
    UNKNOWN("unknown"),
}

internal object TurnTakingSerializer :
    WireEnumSerializer<TurnTaking>("TurnTaking", TurnTaking.entries, { it.wire }, TurnTaking.UNKNOWN)

/** Who detects that the user talked over a reply. */
@Serializable(with = BargeInModeSerializer::class)
internal enum class BargeInMode(val wire: String) {
    /** The plugin sends `barge_in`. */
    NATIVE("native"),

    /** The host decides and sends `reply.cancel` and `item.truncate`. */
    HOST("host"),

    /** A value this reader does not know; the host refuses the plugin. */
    UNKNOWN("unknown"),
}

internal object BargeInModeSerializer :
    WireEnumSerializer<BargeInMode>("BargeInMode", BargeInMode.entries, { it.wire }, BargeInMode.UNKNOWN)

/** Whether `user.turn.started` and `user.turn.ended` exist. */
@Serializable(with = UserTurnEventsSerializer::class)
internal enum class UserTurnEvents(val wire: String) {
    /** From the audio. */
    NATIVE("native"),

    /** Only inferable from caption deltas. */
    DERIVED("derived"),

    /** Never sent. */
    NONE("none"),

    /** A value this reader does not know. */
    UNKNOWN("unknown"),
}

internal object UserTurnEventsSerializer :
    WireEnumSerializer<UserTurnEvents>("UserTurnEvents", UserTurnEvents.entries, { it.wire }, UserTurnEvents.UNKNOWN)

/** Whether the model can call host-offered tools. */
@Serializable(with = ToolSupportSerializer::class)
internal enum class ToolSupport(val wire: String) {
    /** The model calls the tools of `session.open`. */
    NATIVE("native"),

    /** No tools or delegation. */
    NONE("none"),

    /** A value this reader does not know; the host refuses the plugin. */
    UNKNOWN("unknown"),
}

internal object ToolSupportSerializer :
    WireEnumSerializer<ToolSupport>("ToolSupport", ToolSupport.entries, { it.wire }, ToolSupport.UNKNOWN)

/** The user transcript events a plugin emits. */
@Serializable(with = UserAsrSerializer::class)
internal enum class UserAsr(val wire: String) {
    /** Partials, then a final. */
    PARTIALS("partials"),

    /** A final only. */
    FINAL("final"),

    /** None. */
    NONE("none"),

    /** A value this reader does not know. */
    UNKNOWN("unknown"),
}

internal object UserAsrSerializer :
    WireEnumSerializer<UserAsr>("UserAsr", UserAsr.entries, { it.wire }, UserAsr.UNKNOWN)

/** A session property `session.update` may change mid-call. */
@Serializable(with = SessionUpdateFieldSerializer::class)
internal enum class SessionUpdateField(val wire: String) {
    /** Automatic or manual turn detection. */
    TURN_DETECTION("turn_detection"),

    /** The voice. */
    VOICE("voice"),

    /** The offered tools. */
    TOOLS("tools"),

    /** A field this reader does not know. */
    UNKNOWN("unknown"),
}

internal object SessionUpdateFieldSerializer : WireEnumSerializer<SessionUpdateField>(
    "SessionUpdateField", SessionUpdateField.entries, { it.wire }, SessionUpdateField.UNKNOWN,
)
