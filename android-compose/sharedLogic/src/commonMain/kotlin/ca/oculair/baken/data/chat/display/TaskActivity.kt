package ca.oculair.baken.data.chat.display

import ca.oculair.baken.data.model.UiSubagentNotification
import ca.oculair.baken.data.model.isCommand

/** What produced a task notification; each client names it in its own copy. */
enum class TaskActivity { Command, Subagent, Task }

/** A task notification alone is not evidence of a subagent invocation. */
fun UiSubagentNotification.activity(): TaskActivity = when {
    isCommand() -> TaskActivity.Command
    !subagentAgentId.isNullOrBlank() -> TaskActivity.Subagent
    else -> TaskActivity.Task
}
