package ca.oculair.baken.data.model.notification

/** Fixed wire vocabulary; compile the per-tag expressions once, not for every parsed field. */
internal enum class NotificationTag(wire: String) {
    USAGE("usage"),
    RESULT("result"),
    TOOL_CALL_ID("tool_call_id"),
    TOOL_CALL_ID_CAMEL("toolCallId"),
    STATUS("status"),
    STATE("state"),
    EVENT("event"),
    SUMMARY("summary"),
    TRANSCRIPT("transcript"),
    TASK_ID("task-id"),
    TASK_ID_UNDERSCORE("task_id"),
    TASK_ID_CAMEL("taskId"),
    AGENT_ID("agent_id"),
    AGENT_ID_CAMEL("agentId"),
    ;

    val pattern = Regex("<$wire(?:\\s[^>]*)?>([\\s\\S]*?)</$wire>", RegexOption.IGNORE_CASE)
}
