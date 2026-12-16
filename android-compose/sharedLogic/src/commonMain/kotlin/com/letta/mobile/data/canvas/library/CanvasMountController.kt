package com.letta.mobile.data.canvas.library

import com.letta.mobile.data.canvas.CanvasSession
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.ConversationId

/**
 * One conversation's shared resolve/select/default actions over an explicit host [authority].
 * Hosts retain the mount until a ready callback. [beforeSwitch] is the lifecycle owner's existing
 * close barrier (for example `NotebookNoteSession.prepareClose`); it must be explicitly supplied,
 * even when that owner has no open note. No note session or second lifecycle is created here.
 * Invoke actions on the library's owner dispatcher. Library state reports failures.
 */
class CanvasMountController(
    /** The same authorized library that supplies the picker and switch stages. */
    val library: CanvasLibraryController,
    private val authority: CanvasMountAuthority,
    /** Conversation whose durable binding this controller resolves and replaces. */
    val conversationId: ConversationId,
    /** Agent whose default may seed an unbound conversation; null omits the default action. */
    val agentId: AgentId?,
    private val beforeSwitch: suspend () -> Boolean,
) {
    /** Resolves binding, then default, then conversation creation; persists before mounting. */
    fun resolve(onReady: (CanvasSession) -> Unit) =
        library.resolveConversation(conversationId, agentId, authority, onReady)

    /** Closes the owned note, drains the drawing, settles writes and replaces only this binding. */
    fun switchTo(
        id: CanvasId,
        current: CanvasSession,
        prepareCurrent: suspend () -> Boolean,
        onReady: (CanvasSession) -> Unit,
    ) = library.switchTo(
        id,
        current,
        prepareCurrent = { beforeSwitch() && prepareCurrent() },
        persistSelection = { authority.replaceBinding(conversationId, it) },
        onReady = onReady,
    )

    /** Separate durable default action. Success invokes only [onSaved], never a mount callback. */
    fun setAgentDefault(id: CanvasId, onSaved: () -> Unit) =
        library.setAgentDefault(checkNotNull(agentId) { "Canvas agent is unavailable" }, id, authority, onSaved)
}
