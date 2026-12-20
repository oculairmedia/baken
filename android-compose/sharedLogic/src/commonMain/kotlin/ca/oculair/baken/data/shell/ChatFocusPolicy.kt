package ca.oculair.baken.data.shell

import kotlinx.coroutines.CancellationException

/** Unresolved availability is not a rejection. Unbound standalone chat has no owner veto. */
val ShellWorkspaceState?.chatFocusAvailable: Boolean
    get() = this?.agentAvailability != FocusAvailability.Unavailable &&
        this?.conversationAvailability != FocusAvailability.Unavailable

/** A route without a selected writer can still present through its host. */
fun CurrentFocusRequest?.matchesChatRuntime(runtimeGeneration: Long?): Boolean =
    runtimeGeneration == null || this?.sourceGeneration == runtimeGeneration

/** Readiness can suspend. Never mark a conversation ready for an owner that lost focus meanwhile. */
suspend fun prepareFocusedChat(isCurrent: () -> Boolean, prepare: suspend () -> Unit) {
    if (!isCurrent()) throw CancellationException("Chat focus superseded")
    prepare()
    if (!isCurrent()) throw CancellationException("Chat focus superseded")
}
