package com.letta.mobile.data.lanes.reply

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One input's claimed replies, shared by content construction and acceptance settlement. */
class ReplyAttachment(private val store: ReplyStore?, private val replies: List<HeldReply>) {
    /** The original user text follows the host-owned blocks unchanged. */
    fun text(original: String): String = ReplyStore.prepend(replies, original)

    /** Preserves structured user content, inserting a separate untrusted text part first. */
    fun parts(original: JsonArray?): JsonArray? = when {
        replies.isEmpty() -> original
        original == null -> null
        else -> JsonArray(listOf(buildJsonObject {
            put("type", "text")
            put("text", text(""))
        }) + original)
    }

    /** Confirms upstream acceptance of this attachment. */
    suspend fun consume() { store?.consume(replies) }

    /** A refused input leaves its replies available. */
    suspend fun release() { store?.release(replies) }
}

/** Claims replies for the wrapper's content and protocol paths using the same attachment. */
suspend fun ReplyStore?.attachment(origin: ReplyOrigin, token: ReplyInputToken): ReplyAttachment =
    ReplyAttachment(this, this?.held(origin, token).orEmpty())
