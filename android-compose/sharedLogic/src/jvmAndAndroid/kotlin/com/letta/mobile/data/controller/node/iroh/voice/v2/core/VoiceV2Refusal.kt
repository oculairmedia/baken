package com.letta.mobile.data.controller.node.iroh.voice.v2.core

import com.letta.mobile.data.voice.host.v2.HostVoiceV2ErrorCode

/** A refusal with one code of the v2 closed set; the route answers exactly [code]'s wire string. Carries no text. */
internal class VoiceV2Refusal(val code: HostVoiceV2ErrorCode) : Exception(code.wire)

/** Refuses the request with [code]. */
internal fun voiceV2Refuse(code: HostVoiceV2ErrorCode): Nothing = throw VoiceV2Refusal(code)

/** Refuses the request as malformed. */
internal fun voiceV2Invalid(): Nothing = voiceV2Refuse(HostVoiceV2ErrorCode.INVALID_REQUEST)
