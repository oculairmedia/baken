package com.letta.mobile.data.lanes.reply

import kotlin.jvm.JvmInline

/** Authenticated peer identity, never supplied by the reply body. */
data class ReplyPeer(val agent: String, val endpoint: String)

/** One authenticated envelope presented to correlation admission. */
data class ReplyInbound(val correlation: String, val recipient: String, val sender: ReplyPeer,
    val messageKey: String, val body: String, val more: Boolean = false)

/** Agent selected by the host's verified request tool. */
@JvmInline
value class ReplyAgent(val value: String)

/** Wrapper input identity owning a held-reply claim. */
@JvmInline
value class ReplyInputToken(val value: String)
