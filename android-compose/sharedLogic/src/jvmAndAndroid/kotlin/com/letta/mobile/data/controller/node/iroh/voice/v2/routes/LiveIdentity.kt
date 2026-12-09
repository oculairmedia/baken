package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.LiveMeta

/** Opt-out switch for the chat excerpt of a live call: on unless `BAKEN_LIVE_CONTEXT` is `0`, `false` or `off`. */
internal fun liveContextEnabled(env: (String) -> String? = System::getenv): Boolean =
    env("BAKEN_LIVE_CONTEXT")?.trim()?.lowercase() !in setOf("0", "false", "off")

internal fun interface LiveMetaReader {
    suspend fun read(mayRead: () -> Boolean): LiveMeta

    companion object {
        val None = LiveMetaReader { LiveMeta() }
    }
}
