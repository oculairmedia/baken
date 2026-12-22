package ca.oculair.baken.data.model

/**
 * The status a Monitor event gets: letta-code sends each event as a `<task-notification>` with no
 * `<status>` and a `<result><event>…</event></result>`, so it is not a completion.
 */
internal const val MONITOR_EVENT_STATUS = "event"

/** The background tasks whose reports are shell output: `Bash` (`bash_N`) and `exec_command`. */
fun UiSubagentNotification.isCommand(): Boolean =
    COMMAND_TASK_PREFIXES.any { taskId?.startsWith(it) == true }

private val COMMAND_TASK_PREFIXES = listOf("bash_", "exec_")

fun extractSubagentNotification(raw: String): UiSubagentNotification? {
    val blockStart = raw.indexOf("<task-notification", ignoreCase = true)
    if (blockStart < 0) return null
    val blockEnd = raw.indexOf("</task-notification>", startIndex = blockStart, ignoreCase = true)
    val xmlEnd = if (blockEnd >= 0) blockEnd + "</task-notification>".length else raw.length
    val block = raw.substring(blockStart, xmlEnd)
    val tail = raw.substring(xmlEnd)
    val usage = block.xmlTag(NotificationTag.USAGE)
    val result = block.xmlTag(NotificationTag.RESULT)
    return UiSubagentNotification(
        toolCallId = block.firstTag(NotificationTag.TOOL_CALL_ID, NotificationTag.TOOL_CALL_ID_CAMEL),
        status = block.notificationStatus(),
        summary = block.xmlTag(NotificationTag.SUMMARY),
        result = result,
        usage = usage,
        durationMs = usage?.durationMillisFromUsage(),
        transcriptUri = block.xmlTag(NotificationTag.TRANSCRIPT)
            ?: listOf(tail, block).firstNotNullOfOrNull { text -> TRANSCRIPT_MARKERS.firstNotNullOfOrNull(text::lineAfter) },
        taskId = block.firstTag(NotificationTag.TASK_ID, NotificationTag.TASK_ID_UNDERSCORE, NotificationTag.TASK_ID_CAMEL),
        subagentAgentId = block.notificationAgentId(result),
    )
}

/** Where a transcript path follows the block, most specific first. */
private val TRANSCRIPT_MARKERS = listOf("Full transcript available at", "Full transcript at", "Full transcript:")

/** The block's status; a Monitor event carries none, and is not a completion. */
private fun String.notificationStatus(): String =
    firstTag(NotificationTag.STATUS, NotificationTag.STATE)
        ?: if (xmlTag(NotificationTag.EVENT) != null) MONITOR_EVENT_STATUS else "completed"

/** The first of [tags] the block carries. */
private fun String.firstTag(vararg tags: NotificationTag): String? = tags.firstNotNullOfOrNull { xmlTag(it) }

private val RESULT_HEADER_AGENT_ID = Regex("(?:^|\\s)agent_id=(\\S+)")

private fun String.notificationAgentId(result: String?): String? =
    firstTag(NotificationTag.AGENT_ID, NotificationTag.AGENT_ID_CAMEL)
        // Only the labelled result header is identity evidence, never later prose.
        ?: RESULT_HEADER_AGENT_ID.find(result?.lineSequence()?.firstOrNull().orEmpty())?.groupValues?.get(1)

/** Fixed wire vocabulary; compile the same per-tag expressions once, not for every parsed field. */
private enum class NotificationTag(wire: String) {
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

private fun String.xmlTag(tag: NotificationTag): String? {
    val match = tag.pattern.find(this)
        ?.groupValues
        ?.getOrNull(1)
        ?: return null
    return match
        .removePrefix("<![CDATA[")
        .removeSuffix("]]>")
        .decodeXmlEntities()
        .trim()
        .takeIf { it.isNotBlank() }
}

private fun String.lineAfter(marker: String): String? {
    val index = indexOf(marker, ignoreCase = true)
    if (index < 0) return null
    val start = index + marker.length
    val end = indexOf('\n', start).let { if (it < 0) length else it }
    return substring(start, end)
        .trim()
        .trimStart(':')
        .trim()
        .decodeXmlEntities()
        .takeIf { it.isNotBlank() }
}

private fun String.decodeXmlEntities(): String =
    replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")

private fun String.durationMillisFromUsage(): Long? {
    lineSequence().forEach { line ->
        val trimmed = line.trim()
        if (!trimmed.startsWith("duration_ms", ignoreCase = true)) return@forEach
        val value = trimmed.substringAfter(':', missingDelimiterValue = "")
            .trim()
            .takeIf { it.isNotBlank() }
            ?: return@forEach
        value.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
    }
    return null
}
