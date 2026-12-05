package com.letta.mobile.data.controller.node.iroh.voice.v2.core

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2ErrorCode as ContractV2ErrorCode

/**
 * The closed set of failures the voice host answers with, as the contract names them: each entry is exactly one of v1's
 * [HostVoiceErrorCode]s or one of the v2-only [ContractV2ErrorCode]s, so [wire], [retryable] and [voiceCode] are the
 * contract's own and cannot drift from it. A device that is not the active one is always `voice.v2.standby`.
 */
internal enum class VoiceV2Failure(
    /** The v1 code this is, or null for a v2-only code. */
    private val v1: HostVoiceErrorCode?,
    /** The v2-only code this is, or null for a v1 code. */
    private val v2: ContractV2ErrorCode?,
) {
    NOT_CONFIGURED(HostVoiceErrorCode.NOT_CONFIGURED, null),
    INVALID_REQUEST(HostVoiceErrorCode.INVALID_REQUEST, null),
    REVISION_CONFLICT(HostVoiceErrorCode.REVISION_CONFLICT, null),
    STANDBY(null, ContractV2ErrorCode.STANDBY),
    NO_TARGET(null, ContractV2ErrorCode.NO_TARGET),
    UNKNOWN_PHRASE(null, ContractV2ErrorCode.UNKNOWN_PHRASE),
    UNKNOWN_MODEL(null, ContractV2ErrorCode.UNKNOWN_MODEL),
    UNKNOWN_TURN(null, ContractV2ErrorCode.UNKNOWN_TURN),
    BUSY(HostVoiceErrorCode.BUSY, null),
    UPSTREAM_UNREACHABLE(HostVoiceErrorCode.UPSTREAM_UNREACHABLE, null),
    UPSTREAM_UNRESOLVED(HostVoiceErrorCode.UPSTREAM_UNRESOLVED, null),
    UPSTREAM_UNAUTHORIZED(HostVoiceErrorCode.UPSTREAM_UNAUTHORIZED, null),
    UPSTREAM_REJECTED(HostVoiceErrorCode.UPSTREAM_REJECTED, null),
    UPSTREAM_BAD_RESPONSE(HostVoiceErrorCode.UPSTREAM_BAD_RESPONSE, null),
    UPSTREAM_TIMEOUT(HostVoiceErrorCode.UPSTREAM_TIMEOUT, null),
    CANCELLED(HostVoiceErrorCode.CANCELLED, null),
    NOT_AUTHORIZED(HostVoiceErrorCode.NOT_AUTHORIZED, null),
    UNSUPPORTED(HostVoiceErrorCode.UNSUPPORTED, null),
    INTERNAL(HostVoiceErrorCode.INTERNAL, null),
    ;

    /** The exact `error` string on the wire. */
    val wire: String get() = v1?.wire ?: checkNotNull(v2).wire

    /** Whether sending the same request again may succeed. */
    val retryable: Boolean get() = v1?.retryable ?: checkNotNull(v2).retryable

    /** The voice loop's code for this failure. */
    val voiceCode: VoiceErrorCode get() = v1?.voiceCode ?: checkNotNull(v2).voiceCode

    /** Mapping from the v1 codes the sidecar and credential adapters speak. */
    companion object {
        /** The failure for a v1 [code]. */
        fun of(code: HostVoiceErrorCode): VoiceV2Failure = when (code) {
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

/** A refusal with one code of the closed set; the route answers exactly [code]'s wire string. Carries no text. */
internal class VoiceV2Refusal(val code: VoiceV2Failure) : Exception(code.wire)

/** Refuses the request with [code]. */
internal fun voiceV2Refuse(code: VoiceV2Failure): Nothing = throw VoiceV2Refusal(code)

/** Refuses the request as malformed. */
internal fun voiceV2Invalid(): Nothing = voiceV2Refuse(VoiceV2Failure.INVALID_REQUEST)
