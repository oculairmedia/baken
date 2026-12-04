package com.letta.mobile.data.voice.host.v2

import com.letta.mobile.data.rpcwire.AdminRpcErrors
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The closed set of failures a v2 voice request can end with. [wire] is the exact `error` string of the
 * failed response; it never carries an upstream's response, address or key. The v1 codes keep their
 * wire strings, so a v1 client that sees one reads it as before.
 */
@Serializable
enum class HostVoiceV2ErrorCode(
    /** The `error` string on the wire. */
    val wire: String,
    /** Whether sending the same request again may succeed. */
    val retryable: Boolean,
    /** The voice loop's code for this failure. */
    val voiceCode: VoiceErrorCode,
) {
    /** A needed service (the decision model's key, the sidecar) is not set up. */
    @SerialName("voice.not_configured")
    NOT_CONFIGURED("voice.not_configured", false, VoiceErrorCode.UNAVAILABLE),

    /** The request was malformed or names something unknown (a phrase not in the catalog, a duplicate phrase). */
    @SerialName("voice.invalid_request")
    INVALID_REQUEST("voice.invalid_request", false, VoiceErrorCode.REJECTED),

    /** The stored settings changed since the revision the write named. */
    @SerialName("voice.revision_conflict")
    REVISION_CONFLICT("voice.revision_conflict", false, VoiceErrorCode.REJECTED),

    /** Another device is the active voice device; nothing was done. */
    @SerialName("voice.standby")
    STANDBY("voice.standby", false, VoiceErrorCode.REJECTED),

    /** No device is the active voice device; the caller may select itself. */
    @SerialName("voice.no_active_device")
    NO_ACTIVE_DEVICE("voice.no_active_device", false, VoiceErrorCode.REJECTED),

    /** A call is already active, or the host is at its limit. */
    @SerialName("voice.busy")
    BUSY("voice.busy", true, VoiceErrorCode.BUSY),

    /** The upstream (sidecar, decision model) could not be reached. */
    @SerialName("voice.upstream_unreachable")
    UPSTREAM_UNREACHABLE("voice.upstream_unreachable", true, VoiceErrorCode.UNREACHABLE),

    /** The upstream's host name did not resolve. */
    @SerialName("voice.upstream_unresolved")
    UPSTREAM_UNRESOLVED("voice.upstream_unresolved", true, VoiceErrorCode.UNRESOLVED),

    /** The upstream refused the stored key. */
    @SerialName("voice.upstream_unauthorized")
    UPSTREAM_UNAUTHORIZED("voice.upstream_unauthorized", false, VoiceErrorCode.UNAUTHORIZED),

    /** The upstream refused the request. */
    @SerialName("voice.upstream_rejected")
    UPSTREAM_REJECTED("voice.upstream_rejected", false, VoiceErrorCode.REJECTED),

    /** The upstream answered with something that is not the expected shape. */
    @SerialName("voice.upstream_bad_response")
    UPSTREAM_BAD_RESPONSE("voice.upstream_bad_response", true, VoiceErrorCode.BAD_RESPONSE),

    /** The upstream did not answer within its budget. */
    @SerialName("voice.upstream_timeout")
    UPSTREAM_TIMEOUT("voice.upstream_timeout", true, VoiceErrorCode.TIMED_OUT),

    /** The client cancelled the request. */
    @SerialName("voice.cancelled")
    CANCELLED("voice.cancelled", false, VoiceErrorCode.CANCELLED),

    /** This device's pairing lacks the capability the method needs (the transport's own refusal). */
    @SerialName("forbidden")
    NOT_AUTHORIZED("forbidden", false, VoiceErrorCode.PERMISSION_REQUIRED),

    /** The host does not serve this method. */
    @SerialName("unsupported")
    UNSUPPORTED("unsupported", false, VoiceErrorCode.UNAVAILABLE),

    /** Anything else the host reported, including its own internal errors. */
    @SerialName("internal")
    INTERNAL("internal", true, VoiceErrorCode.ENGINE_FAILED),
    ;

    /** Reading a failed response's `error`. */
    companion object {
        /** The code for [error]: an exact wire code, the unknown-method error, else [INTERNAL]. Never echoes [error]. */
        fun fromWire(error: String?): HostVoiceV2ErrorCode = entries.firstOrNull { it.wire == error }
            ?: if (AdminRpcErrors.isUnknownMethod(error)) UNSUPPORTED else INTERNAL

        /** The v2 code for a v1 [code] (the sidecar and credential adapters speak v1 upstream failures). */
        fun of(code: HostVoiceErrorCode): HostVoiceV2ErrorCode = when (code) {
            HostVoiceErrorCode.NOT_CONFIGURED, HostVoiceErrorCode.CONSENT_REQUIRED -> NOT_CONFIGURED
            HostVoiceErrorCode.INVALID_REQUEST, HostVoiceErrorCode.PAYLOAD_TOO_LARGE,
            HostVoiceErrorCode.INSECURE_TRANSPORT -> INVALID_REQUEST
            HostVoiceErrorCode.UPSTREAM_UNREACHABLE -> UPSTREAM_UNREACHABLE
            HostVoiceErrorCode.UPSTREAM_UNRESOLVED -> UPSTREAM_UNRESOLVED
            HostVoiceErrorCode.UPSTREAM_UNAUTHORIZED -> UPSTREAM_UNAUTHORIZED
            HostVoiceErrorCode.UPSTREAM_REJECTED -> UPSTREAM_REJECTED
            HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE -> UPSTREAM_BAD_RESPONSE
            HostVoiceErrorCode.UPSTREAM_TIMEOUT -> UPSTREAM_TIMEOUT
            HostVoiceErrorCode.BUSY -> BUSY
            HostVoiceErrorCode.REVISION_CONFLICT -> REVISION_CONFLICT
            HostVoiceErrorCode.CANCELLED -> CANCELLED
            HostVoiceErrorCode.NOT_AUTHORIZED -> NOT_AUTHORIZED
            HostVoiceErrorCode.UNSUPPORTED -> UNSUPPORTED
            HostVoiceErrorCode.INTERNAL -> INTERNAL
        }
    }
}

/** A v2 voice request failed with [code]. The message names the code only. */
class HostVoiceV2Exception(
    /** Why the request failed. */
    val code: HostVoiceV2ErrorCode,
) : Exception("Host voice v2 request failed: ${code.wire}")
