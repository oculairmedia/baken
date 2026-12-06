package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.host.v2.base.VoiceAgentId
import com.letta.mobile.data.voice.host.v2.base.VoiceConversationId

// The voice v2 wire names agents and conversations with its own ids; the host's routes convert here, at their edge.

/** This wire agent as the host's domain id. */
internal fun VoiceAgentId.toAgentId(): AgentId = AgentId(value)

/** This domain agent as the voice wire names it. */
internal fun AgentId.toVoiceAgentId(): VoiceAgentId = VoiceAgentId(value)

/** This wire conversation as the host's domain id. */
internal fun VoiceConversationId.toConversationId(): ConversationId = ConversationId(value)

/** This domain conversation as the voice wire names it. */
internal fun ConversationId.toVoiceConversationId(): VoiceConversationId = VoiceConversationId(value)
