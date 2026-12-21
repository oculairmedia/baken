package ca.oculair.baken.data.shell

import ca.oculair.baken.data.model.AgentId

/** Retain the entry request across rebinding, not a later request issued after resolution. */
class WorkspaceChatEntry(private val agent: AgentId) {
    private var entry: CurrentFocusRequest? = null

    /** A replacement owner can have saved the pending mode before the previous owner resolved it. */
    fun reconcile(previous: ShellWorkspaceState?, request: CurrentFocusRequest?, replacement: ShellWorkspaceState) {
        val saved = entry ?: return
        if (previous == null || previous === replacement) return
        if (!previous.holdsEntry(request, saved)) return
        if (!previous.sameSource(replacement) || !saved.isPendingOn(replacement)) return
        previous.currentFocus.conversationId?.let { resolved ->
            replacement.completeFocus(replacement.requestToken(), resolved, agent)
        }
    }

    private fun ShellWorkspaceState.holdsEntry(request: CurrentFocusRequest?, saved: CurrentFocusRequest) =
        request != null && accepts(request) && focusRevision == saved.focusRevision

    private fun ShellWorkspaceState.sameSource(other: ShellWorkspaceState) =
        sourceKey == other.sourceKey && sourceGeneration == other.sourceGeneration

    private fun CurrentFocusRequest.isPendingOn(owner: ShellWorkspaceState): Boolean =
        mode != CurrentFocusChatMode.Exact && mode == owner.currentFocus.chatMode

    /** Remember a fresh binding, keeping an accepted entry on a same-owner rebind. */
    fun remember(request: CurrentFocusRequest?, changed: Boolean) {
        if (changed || entry == null) entry = request
    }
}
