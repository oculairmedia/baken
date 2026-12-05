package com.letta.mobile.data.notify

/** Actions offered for a background result. */
internal enum class ProactiveResultAction { READ, LISTEN }

/** Presentation policy; platform dispatch and microphone permission are separate. */
internal data class ProactiveResultActions(val chime: Boolean = false) {
    val offered: List<ProactiveResultAction> = listOf(ProactiveResultAction.READ, ProactiveResultAction.LISTEN)
}

/** Events that can reach the reply microphone policy. */
internal enum class ProactiveResultEvent { RECEIVE, PLAY, ENABLE_LISTEN_FOR_REPLY }

/** Only an explicit reply action may request microphone access. */
internal fun ProactiveResultEvent.mayRequestReplyMicrophone(): Boolean =
    this == ProactiveResultEvent.ENABLE_LISTEN_FOR_REPLY
