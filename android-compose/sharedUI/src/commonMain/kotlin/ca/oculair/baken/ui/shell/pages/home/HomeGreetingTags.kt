package ca.oculair.baken.ui.shell.pages.home

import ca.oculair.baken.data.model.AgentId

/** Test tags for Home's greeting. */
internal object HomeGreetingTags {
    const val GREETING = "home_greeting"
    const val LINE = "home_greeting_line"
    const val STATUS = "home_greeting_status"
    const val MARK = "home_greeting_mark"
    const val STAGE = "home_greeting_stage"

    fun mascot(agent: AgentId): String = "home_greeting_mascot_${agent.value}"
}
