package com.letta.mobile.data.voice.host.v2.base

import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable

/**
 * An agent as the voice v2 wire names it (`agent_id`). The voice contract keeps its own identities so
 * the wire stays out of the `data.model` dependency cycle; the host converts at its edge.
 */
@JvmInline
@Serializable
value class VoiceAgentId(
    /** The host agent identifier. */
    val value: String,
) {
    override fun toString(): String = value
}

/** A conversation as the voice v2 wire names it (`conversation_id`); see [VoiceAgentId]. */
@JvmInline
@Serializable
value class VoiceConversationId(
    /** The host conversation identifier. */
    val value: String,
) {
    override fun toString(): String = value
}
