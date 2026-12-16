package com.letta.mobile.data.model

internal const val HOME_LANE_TAG = "lane:home"
internal const val WORK_LANE_TAG = "lane:work"
internal const val INBOX_LANE_TAG = "lane:inbox"

/** Apply lane preference, preserving the caller's existing ordering within each lane. */
internal fun <T> preferredInteractiveConversation(
    candidates: List<T>,
    tags: (T) -> List<String>,
    autonomous: (T) -> Boolean,
    newest: (List<T>) -> T?,
): T? {
    if (candidates.none { row -> tags(row).any { it.startsWith("lane:") } }) return newest(candidates)
    val eligible = candidates.filterNot { WORK_LANE_TAG in tags(it) }
    return newest(eligible.filter { HOME_LANE_TAG in tags(it) })
        ?: newest(eligible.filter { INBOX_LANE_TAG !in tags(it) && !autonomous(it) })
        ?: newest(eligible.filter { INBOX_LANE_TAG !in tags(it) })
        ?: newest(eligible.filter { INBOX_LANE_TAG in tags(it) })
}
