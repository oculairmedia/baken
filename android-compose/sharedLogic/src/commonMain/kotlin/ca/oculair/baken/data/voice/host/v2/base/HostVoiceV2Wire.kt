package ca.oculair.baken.data.voice.host.v2.base

import ca.oculair.baken.data.voice.VoiceErrorCode
import kotlin.jvm.JvmInline
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Names, capability and limits of the voice-endpoint v2 contract (`docs/reference/contracts/voice-endpoint-v2.md`). */
object HostVoiceV2Wire {
    /** The contract version every v2 status and write carries. */
    const val CONTRACT_VERSION: Int = 2

    /** Advertised by a host that serves every v2 method; without it a client has no hands-free mode. */
    const val CAPABILITY: String = "voice_endpoint_v2"

    /** Reads the host-owned voice settings. */
    const val SETTINGS_GET: String = "voice.v2.settings.get"

    /** Writes the host-owned voice settings. */
    const val SETTINGS_SET: String = "voice.v2.settings.set"

    /** Lists the wake-model catalog. */
    const val WAKE_CATALOG: String = "voice.v2.wake.catalog"

    /** Streams the bytes of one catalog model; only on a request stream of its own. */
    const val WAKE_ASSET: String = "voice.v2.wake.asset"

    /** Reads this device's standing (active, standby, none). */
    const val DEVICE_STATE: String = "voice.v2.device.state"

    /** Makes this device the active one. */
    const val DEVICE_SELECT: String = "voice.v2.device.select"

    /** Stops this device being the active one. */
    const val DEVICE_RELEASE: String = "voice.v2.device.release"

    /** One hands-free turn, streamed; only on a request stream of its own. */
    const val TURN_START: String = "voice.v2.turn.start"

    /** Cancels a turn by id. */
    const val TURN_CANCEL: String = "voice.v2.turn.cancel"

    /** Re-attaches to a turn after a reconnect, streamed. */
    const val TURN_REJOIN: String = "voice.v2.turn.rejoin"

    /** Opens a live call and says where its audio stream is. */
    const val LIVE_START: String = "voice.v2.live.start"

    /** Ends a live call. */
    const val LIVE_END: String = "voice.v2.live.end"

    /** Reads this device's current call, for a client that restarted mid-call. */
    const val LIVE_STATE: String = "voice.v2.live.state"

    /** Every v2 method. */
    val METHODS: Set<String> = setOf(
        SETTINGS_GET, SETTINGS_SET, WAKE_CATALOG, WAKE_ASSET, DEVICE_STATE, DEVICE_SELECT, DEVICE_RELEASE,
        TURN_START, TURN_CANCEL, TURN_REJOIN, LIVE_START, LIVE_END, LIVE_STATE,
    )

    /** Frame type of the host's push about this device's standing. */
    const val DEVICE_FRAME_TYPE: String = "voice_v2_device"

    /** ALPN of the dedicated live-session connection; its frames are Realtime-shaped JSON events. */
    const val LIVE_ALPN: String = "/letta/voice-live/1"

    /** Longest text of a turn, in characters (the v1 synthesis limit). */
    const val MAX_TURN_TEXT_CHARS: Int = 4_096

    /** Most wake phrases armed at once (the engine's bound). */
    const val MAX_WAKE_ASSIGNMENTS: Int = 8

    /** Most decoded audio bytes one live audio event carries. */
    const val MAX_LIVE_AUDIO_BYTES: Int = 65_536

    /** Most bytes of model one `wake.asset` frame carries, before encoding. */
    const val MAX_ASSET_FRAME_BYTES: Int = 65_536

    /** Longest `text` of a call timeline row, in characters. */
    const val MAX_ROW_TEXT_CHARS: Int = 300

    /** How long a turn survives a dropped connection before the host cancels it, in milliseconds. */
    const val REJOIN_WINDOW_MS: Long = 10_000L

    /** How long a standby host waits for the active device's connection to return, in milliseconds. */
    const val DEVICE_GRACE_MS: Long = 20_000L

    /** The sample rate of live audio and of seed audio, in hertz (Realtime pcm16 at 24 kHz). */
    const val LIVE_SAMPLE_RATE_HZ: Int = 24_000
}

/** A voice turn's id, minted by the client as `voice-<uuid>`: the idempotency key and the journal turn id. */
@JvmInline
@Serializable
value class VoiceTurnId(
    /** The id. */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "VoiceTurnId cannot be blank." }
    }

    override fun toString(): String = value
}

/** A live call's id, minted by the host. */
@JvmInline
@Serializable
value class VoiceCallId(
    /** The id. */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "VoiceCallId cannot be blank." }
    }

    override fun toString(): String = value
}

/** A wake model's stable identity in the catalog (`wake_a`); saved assignments use it, never the label. */
@JvmInline
@Serializable
value class WakeModelId(
    /** The id. */
    val value: String,
) {
    init {
        require(SAFE.matches(value)) { "Invalid WakeModelId" }
    }

    override fun toString(): String = value

    private companion object {
        val SAFE = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
    }
}

/** Opaque version of the host's voice settings; changes on every write. */
@JvmInline
@Serializable
internal value class VoiceSettingsRevision(
    /** The revision. */
    val value: String,
) {
    override fun toString(): String = value
}

/** Opaque version of the wake catalog. */
@JvmInline
@Serializable
internal value class WakeCatalogRevision(
    /** The revision. */
    val value: String,
) {
    override fun toString(): String = value
}

/** The id of an auto-end proposal the host made. */
@JvmInline
@Serializable
internal value class EndProposalId(
    /** The id. */
    val value: String,
) {
    override fun toString(): String = value
}

/**
 * A position or length in call audio, counted in **samples** at the call's sample rate from the start of the
 * stream it belongs to. The contract has no float seconds.
 */
@JvmInline
@Serializable
internal value class CallSample(
    /** The sample count; never negative. */
    val value: Long,
) {
    init {
        require(value >= 0) { "CallSample cannot be negative." }
    }
}

/** A half-open range `[from, to)` of call samples. */
@Serializable
internal data class CallSampleRange(
    /** First sample in the range. */
    val from: CallSample,
    /** First sample after the range. */
    val to: CallSample,
) {
    init {
        require(to.value >= from.value) { "Range ends before it starts." }
    }
}

/**
 * Serialises an enum as its wire string and reads an unknown string as [unknown], so a newer host's value never
 * fails a whole message. Each v2 enum names its own serializer with this.
 */
open class WireEnumSerializer<E : Enum<E>>(
    name: String,
    private val values: List<E>,
    private val wireOf: (E) -> String,
    private val unknown: E,
) : KSerializer<E> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor(name, PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: E) = encoder.encodeString(wireOf(value))

    override fun deserialize(decoder: Decoder): E {
        val raw = decoder.decodeString()
        return values.firstOrNull { wireOf(it) == raw } ?: unknown
    }
}

/**
 * The failures only v2 adds; v1's codes ([ca.oculair.baken.data.voice.host.HostVoiceErrorCode]) keep their meaning.
 * [wire] is the exact `error` string, never extended; [voiceCode] is the voice loop's own code for it.
 */
internal enum class HostVoiceV2ErrorCode(
    /** The `error` string on the wire. */
    val wire: String,
    /** Whether sending the same request again may succeed. */
    val retryable: Boolean,
    /** The voice loop's code for this failure. */
    val voiceCode: VoiceErrorCode,
) {
    /** This device is not the active one; select it first. */
    STANDBY("voice.v2.standby", false, VoiceErrorCode.DEVICE_NOT_SELECTED),

    /** No agent could be resolved: no primary agent set and none named. */
    NO_TARGET("voice.v2.no_target", false, VoiceErrorCode.UNAVAILABLE),

    /** The wake phrase is not assigned to any agent. */
    UNKNOWN_PHRASE("voice.v2.unknown_phrase", false, VoiceErrorCode.REJECTED),

    /** The model id is not in the catalog. */
    UNKNOWN_MODEL("voice.v2.unknown_model", false, VoiceErrorCode.REJECTED),

    /** The turn is unknown to this peer, or expired. */
    UNKNOWN_TURN("voice.v2.unknown_turn", false, VoiceErrorCode.REJECTED),

    /** The call is over. */
    CALL_ENDED("voice.v2.call_ended", false, VoiceErrorCode.CANCELLED),

    /** The client cannot do the codec the call needs. */
    UNSUPPORTED_CODEC("voice.v2.unsupported_codec", false, VoiceErrorCode.UNSUPPORTED_FORMAT),
    ;

    /** Reading a failed response's `error`. */
    companion object {
        /** The v2 code for [error], or null when it is a v1 code, the transport's, or unknown (then use v1's `fromWire`). */
        fun fromWire(error: String?): HostVoiceV2ErrorCode? = entries.firstOrNull { it.wire == error }
    }
}
