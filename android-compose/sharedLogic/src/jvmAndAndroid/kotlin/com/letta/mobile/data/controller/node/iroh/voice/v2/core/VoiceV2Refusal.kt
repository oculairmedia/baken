package com.letta.mobile.data.controller.node.iroh.voice.v2.core

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2ErrorCode

/**
 * A refusal with exactly one code of the v2 contract's closed set: a v1 code (which keeps its meaning in v2) or a
 * v2-only one. The route answers [wire] and nothing else, so no upstream text, address or key reaches a caller or a log.
 */
internal class VoiceV2Refusal private constructor(
    /** The exact `error` string. */
    val wire: String,
    /** The voice loop's code for it. */
    val voiceCode: VoiceErrorCode,
) : Exception(wire) {
    /** A refusal with a v1 code. */
    constructor(code: HostVoiceErrorCode) : this(code.wire, code.voiceCode)

    /** A refusal with a v2-only code. */
    constructor(code: HostVoiceV2ErrorCode) : this(code.wire, code.voiceCode)
}

/** Refuses the request with the v1 [code]. */
internal fun voiceV2Refuse(code: HostVoiceErrorCode): Nothing = throw VoiceV2Refusal(code)

/** Refuses the request with the v2-only [code]. */
internal fun voiceV2Refuse(code: HostVoiceV2ErrorCode): Nothing = throw VoiceV2Refusal(code)
