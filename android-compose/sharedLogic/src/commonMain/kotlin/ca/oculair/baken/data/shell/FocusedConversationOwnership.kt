package ca.oculair.baken.data.shell

import ca.oculair.baken.data.model.ConversationId

/** Only a definitive miss can invalidate the captured target. A stale miss is silent. */
internal fun ShellWorkspaceState?.conversationLookupError(request: CurrentFocusRequest?, missing: Boolean): String? {
    if (!missing) return "Could not load this conversation. Try again."
    if (this != null) {
        if (request == null) return null
        if (!reportAvailability(request, conversation = FocusAvailability.Unavailable)) return null
    }
    return "This conversation is unavailable."
}

/** A delete completing after navigation cannot invalidate the new target. */
internal fun ShellWorkspaceState.reportDeletedConversation(request: CurrentFocusRequest?, deleted: ConversationId) {
    if (request?.exactConversation == deleted) reportAvailability(request, conversation = FocusAvailability.Unavailable)
}
