package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.LiveMeta

internal fun interface LiveMetaReader {
    suspend fun read(mayRead: () -> Boolean): LiveMeta

    companion object {
        val None = LiveMetaReader { LiveMeta() }
    }
}
