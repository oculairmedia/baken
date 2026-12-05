package com.letta.mobile.notify

/** Actions offered when a background result is made available. */
internal enum class ProactiveResultAction {
    READ,
    LISTEN,
}

/** Presentation policy only; action handling and microphone access belong to their respective owners. */
internal data class ProactiveResultActions(val chime: Boolean = false) {
    val offered: List<ProactiveResultAction> = listOf(ProactiveResultAction.READ, ProactiveResultAction.LISTEN)
}

/** Event classification for the reply-window permission boundary. */
internal enum class ProactiveResultEvent {
    RECEIVE,
    PLAY,
    ENABLE_LISTEN_FOR_REPLY,
}

/** Receiving or playing an update must never itself request microphone access. */
internal fun ProactiveResultEvent.mayRequestReplyMicrophone(): Boolean =
    this == ProactiveResultEvent.ENABLE_LISTEN_FOR_REPLY
