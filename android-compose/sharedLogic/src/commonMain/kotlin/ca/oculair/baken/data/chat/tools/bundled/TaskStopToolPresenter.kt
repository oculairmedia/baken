package ca.oculair.baken.data.chat.tools.bundled

import ca.oculair.baken.data.chat.tools.ToolCallFacts
import ca.oculair.baken.data.chat.tools.ToolInset
import ca.oculair.baken.data.chat.tools.ToolMatcher
import ca.oculair.baken.data.chat.tools.ToolPresenter
import ca.oculair.baken.data.chat.tools.ToolPresenterScope
import ca.oculair.baken.data.chat.tools.ToolStepLine
import ca.oculair.baken.data.chat.tools.ToolVerb

/** letta-code's `TaskStop` (formerly `KillBash` / `KillShell`): "Stopped task bash_3", and nothing to open. */
internal object TaskStopToolPresenter : ToolPresenter {
    override val id: String = "task-stop"

    override val matcher: ToolMatcher = ToolMatcher(listOf("TaskStop", "KillBash", "KillShell", "task_stop"))

    override fun line(call: ToolCallFacts, scope: ToolPresenterScope): ToolStepLine =
        ToolStepLine(verb = ToolVerb.Stopped, target = taskLabel(call.taskId()), presenterId = id, expandable = false)

    // The approved mockup: stopping a task is its line.
    override fun inset(call: ToolCallFacts, scope: ToolPresenterScope): ToolInset? = null
}
